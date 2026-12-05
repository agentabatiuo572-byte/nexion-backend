#!/usr/bin/env python3
"""Loopback Cregis payouts, deposits and EVM proof for a local Java backend."""

import argparse
from dataclasses import dataclass
from decimal import Decimal
import hashlib
from http.client import HTTPConnection, HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import itertools
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import ssl
import subprocess
from tempfile import TemporaryDirectory
from threading import Lock
import time
from urllib.parse import urlsplit


LOOPBACK = "127.0.0.1"
CALLBACK_BASE = "/api/cregis/callbacks"
CALLBACK_PATH = CALLBACK_BASE + "/payout"
DEPOSIT_PATH = CALLBACK_BASE + "/deposit"
CHAIN_ID = "2510"
TOKEN = "0x55d398326f99059ff775485246999027b3197955"
CURRENCY = f"{CHAIN_ID}@{TOKEN}"
TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
SENDER = "0x" + "12" * 20
HEAD = 100_000
TERMINAL = {2, 4, 6, 7}
ADDRESS_RE = re.compile(r"0x[0-9a-f]{40}", re.I)


@dataclass(frozen=True)
class Network:
    chain_id: str
    token: str
    rpc_id: str
    decimals: int


NETWORKS = {
    "BEP20": Network(CHAIN_ID, TOKEN, "0x38", 18),
    "ERC20": Network("60", "0xdac17f958d2ee523a2206206994597c13d831ec7", "0x1", 6),
}


def signature(api_key, fields):
    # Cregis uses MD5 over the project key and sorted, nonempty scalar fields.
    material = api_key + "".join(
        f"{key}{value}" for key, value in sorted(fields.items())
        if key != "sign" and value is not None and value != ""
    )
    return hashlib.md5(material.encode(), usedforsecurity=False).hexdigest()


def block_hash(network, number):
    prefix = "local-bsc" if network == "BEP20" else "local-eth"
    return "0x" + hashlib.sha256(f"{prefix}-block-{number}".encode()).hexdigest()


def address_topic(address):
    return "0x" + "0" * 24 + address[2:]


def transfer_log(network, number, txid, sender, recipient, units):
    return dict(blockNumber=hex(number), blockHash=block_hash(network, number), transactionHash=txid,
                address=NETWORKS[network].token, logIndex="0x0",
                topics=[TRANSFER_TOPIC, address_topic(sender), address_topic(recipient)], data=f"0x{units:064x}")


def amount_units(amount, decimals):
    whole, _, fraction = amount.partition(".")
    return int(whole + fraction.rstrip("0").ljust(decimals, "0"))


def receipt(log):
    block = {key: log[key] for key in ("blockNumber", "blockHash", "transactionHash")}
    return dict(**block, status="0x1", logs=[log])


@dataclass
class Payout:
    cid: int
    key: str
    address: str
    amount: str
    status: int = 5
    confirmations: int = 32
    response_lost: bool = False
    txid: str = ""
    block_height: int = 0
    create_requests: int = 1
    query_requests: int = 0
    callback: dict | None = None

    def snapshot(self, project_id):
        data = dict(pid=project_id, cid=self.cid, third_party_id=self.key, address=self.address,
                    amount=self.amount, status=self.status, chain_id=CHAIN_ID, token_id=TOKEN,
                    currency=CURRENCY)
        if self.status == 6:
            data["txid"] = self.txid
        return data


@dataclass
class Deposit:
    cid: int
    txid: str
    network: str
    address: str
    sender: str
    amount: str
    block_height: int
    trade: str = "valid"
    proof: str = "valid"
    scan: bool = False
    query_requests: int = 0
    proof_requests: int = 0
    callback: dict | None = None

    def snapshot(self, project_id):
        network = NETWORKS[self.network]
        return dict(pid=project_id, cid=self.cid, chain_id=network.chain_id, token_id=network.token,
                    address=self.address, txid=self.txid, amount=self.amount, block_height=self.block_height)

    def log(self):
        decimals = NETWORKS[self.network].decimals
        if self.proof not in ("valid", "mismatched"):
            return None
        if len(self.amount.partition(".")[2].rstrip("0")) > decimals:
            return None
        units = amount_units(self.amount, decimals)
        if self.proof == "mismatched":
            units += 1
        return transfer_log(self.network, self.block_height, self.txid, self.sender, self.address, units)


class Simulator:
    def __init__(self, base_url, java_port, project_id, api_key, control_token):
        self.callback_url = base_url + CALLBACK_PATH
        self.deposit_callback_url = base_url + DEPOSIT_PATH
        self.java_port = java_port
        self.project_id = project_id
        self.api_key = api_key
        self.control_token = control_token
        self.payouts = {}
        self.by_cid = {}
        self.plans = {}
        self.deposits = {}
        self.deposits_by_txid = {}
        self.addresses = set()
        self.chain = {network: [(HEAD, int(time.time()))] for network in NETWORKS}
        # Avoid reusing CIDs in a retained Java database after a simulator restart.
        self.cids = itertools.count((1 << 48) + secrets.randbits(48))
        self.lock = Lock()

    def status(self, payout):
        return payout.snapshot(self.project_id) | dict(
            createRequests=payout.create_requests, queryRequests=payout.query_requests,
            dropCreateResponse=payout.response_lost,
            confirmations=self.head("BEP20") - payout.block_height + 1 if payout.status == 6 and payout.confirmations else 0,
        )

    def create(self, fields):
        if fields.get("callback_url") != self.callback_url or fields.get("currency") != CURRENCY:
            raise ValueError("Expected the simulator HTTPS callback URL and BEP20 currency")
        key = payout_key(fields.get("third_party_id"))
        address, amount = fields.get("address"), fields.get("amount")
        if not isinstance(address, str) or not re.fullmatch(r"0x[0-9a-f]{40}", address, re.I):
            raise ValueError("Invalid BEP20 payout address")
        if (not isinstance(amount, str) or not re.fullmatch(r"[0-9]{1,18}(\.[0-9]{1,18})?", amount)
                or Decimal(amount) <= 0):
            raise ValueError("Invalid payout amount")
        with self.lock:
            previous = self.payouts.get(key)
            if previous is not None:
                previous.create_requests += 1
                if address.lower() != previous.address or Decimal(amount) != Decimal(previous.amount):
                    raise ValueError("Provider request key already has a different payout snapshot")
                return previous.cid, False, previous.response_lost
            plan = self.plans.pop(key, {})
            cid = next(self.cids)
            payout = Payout(cid, key, address.lower(), amount, status=plan.get("status", 5),
                            confirmations=plan.get("confirmations", 32),
                            response_lost=plan.get("dropCreateResponse", False),
                            txid="0x" + secrets.token_hex(32))
            payout.block_height = self.head("BEP20") - payout.confirmations + 1
            self.payouts[key] = payout
            self.by_cid[cid] = payout
            return cid, payout.response_lost, False

    def configure(self, fields, send_callback=False):
        key = payout_key(fields.get("key"))
        allowed = {"key", "status", "confirmations", "replay" if send_callback else "dropCreateResponse"}
        if fields.keys() - allowed:
            raise ValueError("Unknown control field")
        status = fields.get("status")
        if "status" in fields and (type(status) is not int or status not in TERMINAL):
            raise ValueError("status must be 2, 4, 6 or 7")
        confirmations = fields.get("confirmations")
        if "confirmations" in fields and (type(confirmations) is not int or not 0 <= confirmations <= HEAD):
            raise ValueError(f"confirmations must be between 0 and {HEAD}")
        for flag in ("replay", "dropCreateResponse"):
            if flag in fields and type(fields[flag]) is not bool:
                raise ValueError(f"{flag} must be a boolean")
        with self.lock:
            payout = self.payouts.get(key)
            if payout is None:
                if send_callback:
                    raise KeyError("Unknown payout key")
                plan = self.plans.setdefault(key, {})
                plan.update((name, value) for name, value in fields.items() if name != "key")
                return {"key": key, "plan": dict(plan)}
            if "dropCreateResponse" in fields:
                raise ValueError("Configure a lost response before accepting the create request")
            if fields.get("replay"):
                if status is not None or confirmations is not None:
                    raise ValueError("Replay uses the previous callback without changes")
                if payout.callback is None or payout.callback["status"] != payout.status:
                    raise ValueError("No previous callback matches the current payout status")
                return payout.callback
            if confirmations is not None or status == 6 and payout.status != 6:
                payout.block_height = self.head("BEP20") - (payout.confirmations if confirmations is None else confirmations) + 1
            if status is not None:
                payout.status = status
            if confirmations is not None:
                payout.confirmations = confirmations
            if not send_callback:
                return self.status(payout)
            if payout.status not in TERMINAL:
                raise ValueError("Set a callback status of 2, 4, 6 or 7")
            payload = payout.snapshot(self.project_id)
            payload.update(nonce=secrets.token_hex(3), timestamp=time.time_ns() // 1_000_000)
            payload["sign"] = signature(self.api_key, payload)
            payout.callback = payload
            return payload

    def head(self, network):
        return self.chain[network][-1][0]

    def advance(self, network, number):
        if number > self.head(network):
            self.chain[network].append((number, int(time.time())))

    def block_time(self, network, number):
        for tip, timestamp in self.chain[network]:
            if number <= tip:
                return timestamp - (HEAD - number) * 3 if tip == HEAD else timestamp
        return None

    def chain_status(self, fields=None):
        with self.lock:
            if fields is not None:
                if fields.keys() - {"network", "blocks"}:
                    raise ValueError("Unknown chain control field")
                network = network_name(fields)
                blocks = fields.get("blocks")
                if type(blocks) is not int or not 1 <= blocks <= HEAD:
                    raise ValueError(f"blocks must be between 1 and {HEAD}")
                self.advance(network, self.head(network) + blocks)
            return {"heads": {network: self.head(network) for network in NETWORKS},
                    "addressCount": len(self.addresses)}

    def deposit_status(self, deposit):
        return deposit.snapshot(self.project_id) | dict(
            network=deposit.network, sender=deposit.sender, blockHeight=deposit.block_height,
            confirmations=max(0, self.head(deposit.network) - deposit.block_height + 1),
            trade=deposit.trade, proof=deposit.proof, scan=deposit.scan,
            queryRequests=deposit.query_requests, proofRequests=deposit.proof_requests,
        )

    def configure_deposit(self, fields):
        settings = {"trade", "proof", "scan", "confirmations"}
        creating = "cid" not in fields
        allowed = settings | ({"network", "address", "amount", "sender", "blockHeight"} if creating else {"cid"})
        if fields.keys() - allowed:
            raise ValueError("Unknown deposit control field")
        if "trade" in fields and fields["trade"] not in ("valid", "absent", "mismatched", "ambiguous"):
            raise ValueError("trade must be valid, absent, mismatched or ambiguous")
        if "proof" in fields and fields["proof"] not in ("valid", "absent", "mismatched", "unavailable"):
            raise ValueError("proof must be valid, absent, mismatched or unavailable")
        if "scan" in fields and type(fields["scan"]) is not bool:
            raise ValueError("scan must be a boolean")
        confirmations = fields.get("confirmations", 32 if creating else 0)
        if type(confirmations) is not int or not 0 <= confirmations <= HEAD:
            raise ValueError(f"confirmations must be between 0 and {HEAD}")

        with self.lock:
            if creating:
                network = network_name(fields)
                address = evm_address(fields.get("address"))
                sender = evm_address(fields.get("sender", SENDER))
                amount = fields.get("amount")
                if (not isinstance(amount, str) or not re.fullmatch(r"[0-9]{1,12}(\.[0-9]{1,18})?", amount)
                        or Decimal(amount) <= 0):
                    raise ValueError("Use a positive deposit amount string with at most 12 whole and 18 fractional digits")
                next_block = self.head(network) + 1
                number = fields.get("blockHeight", next_block)
                if type(number) is not int or not 1 <= number <= next_block:
                    raise ValueError("blockHeight must be between 1 and the next block")
                deposit = Deposit(next(self.cids), "0x" + secrets.token_hex(32), network, address, sender, amount, number)
                self.deposits[deposit.cid] = deposit
                self.deposits_by_txid[(network, deposit.txid)] = deposit
            else:
                deposit = self.deposit(fields.get("cid"))

            self.advance(deposit.network, deposit.block_height + confirmations - 1)
            for name in settings - {"confirmations"}:
                if name in fields:
                    setattr(deposit, name, fields[name])
            return self.deposit_status(deposit)

    def deposit(self, cid):
        if type(cid) is not int:
            raise ValueError("An integer deposit CID is required")
        if cid not in self.deposits:
            raise KeyError("Unknown deposit CID")
        return self.deposits[cid]

    def deposit_callback(self, fields):
        if fields.keys() - {"cid", "status", "replay"}:
            raise ValueError("Unknown deposit callback field")
        status, replay = fields.get("status", 1), fields.get("replay", False)
        if type(status) is not int or status not in (1, 2) or type(replay) is not bool:
            raise ValueError("Use callback status 1 or 2 and a boolean replay flag")
        with self.lock:
            deposit = self.deposit(fields.get("cid"))
            if replay:
                if "status" in fields or deposit.callback is None:
                    raise ValueError("Replay requires a previous callback and no status override")
                return deposit.callback
            payload = deposit.snapshot(self.project_id)
            payload.update(currency=f'{payload["chain_id"]}@{payload["token_id"]}', status=status,
                           nonce=secrets.token_hex(3), timestamp=time.time_ns() // 1_000_000)
            payload["sign"] = signature(self.api_key, payload)
            deposit.callback = payload
            return payload

    def deposit_trade_page(self, fields):
        if fields.get("trade_type") != 1 or fields.get("business_type") != 3:
            raise ValueError("Only wallet deposit trade_type=1 and business_type=3 are simulated")
        network = provider_network(fields.get("chain_id"))
        if fields.get("token_id") != NETWORKS[network].token:
            raise ValueError("Token does not match the network")
        txid = fields.get("tx_id")
        with self.lock:
            if isinstance(txid, str):
                deposit = self.deposits_by_txid.get((network, txid.lower()))
                if deposit is not None:
                    deposit.query_requests += 1
                rows = self.deposit_trades(deposit) if deposit is not None and deposit.trade != "absent" else []
                return {"total": len(rows), "rows": rows}
            start, end, page, size = (fields.get(name) for name in
                                      ("blocktime_start", "blocktime_end", "page_num", "page_size"))
            if not all(type(value) is int for value in (start, end, page, size)) or not 0 < start <= end or not (
                    page > 0 and 1 <= size <= 100):
                raise ValueError("Invalid wallet deposit time window or page")
            rows = []
            for deposit in self.deposits.values():
                if deposit.network != network or deposit.trade == "absent":
                    continue
                timestamp = self.block_time(network, deposit.block_height)
                if timestamp is not None and start <= timestamp <= end:
                    rows.extend(self.deposit_trades(deposit))
            return {"total": len(rows), "rows": rows[(page - 1) * size:page * size]}

    def deposit_trades(self, deposit):
        trade = deposit.snapshot(self.project_id)
        trade["to_address"] = trade.pop("address")
        trade.update(status=1, block_time=self.block_time(deposit.network, deposit.block_height))
        if deposit.trade == "mismatched":
            trade["cid"] += 1
        if deposit.trade == "ambiguous":
            return [trade, trade | {"cid": deposit.cid ^ (1 << 47)}]
        return [trade]

    def address_api(self, path, fields):
        if path != "/api/v1/sub_address_balance":
            provider_network(fields.get("chain_id"))
        with self.lock:
            if path == "/api/v1/address/create":
                if fields.get("callback_url") != self.deposit_callback_url:
                    raise ValueError("Expected the simulator HTTPS deposit callback URL")
                address = "0x" + secrets.token_hex(20)
                self.addresses.add(address)
                return {"address": address}
            address = evm_address(fields.get("address"))
            if path == "/api/v1/address/inner":
                return {"result": address in self.addresses}
            if path == "/api/v1/address/legal":
                return {"result": True}
            currency = fields.get("currency")
            for network, asset in NETWORKS.items():
                if currency == f"{asset.chain_id}@{asset.token}":
                    units = self.balance_units(network, address, self.head(network))
                    if units == 0:
                        return {"total": 0, "rows": []}
                    amount = format(Decimal(units).scaleb(-asset.decimals), "f")
                    return {"total": 1, "rows": [dict(pid=self.project_id, currency=currency, address=address,
                                                       total=amount, available=amount, processing="0")]}
            raise ValueError("Unsupported address currency")

    def balance_units(self, network, address, number):
        return sum(int(log["data"], 16) for deposit in self.deposits.values()
                   if deposit.network == network and deposit.address == address and deposit.block_height <= number
                   if (log := deposit.log()) is not None)

    def rpc(self, network, method, params):
        asset = NETWORKS[network]
        if method == "eth_chainId" and not params:
            return asset.rpc_id
        with self.lock:
            head = self.head(network)
            if method == "eth_blockNumber" and not params:
                return hex(head)
            if method == "eth_getBlockByNumber" and len(params) == 2:
                number = rpc_height(params[0], head)
                if 0 <= number <= head:
                    return dict(number=hex(number), hash=block_hash(network, number),
                                timestamp=hex(self.block_time(network, number)))
                return None
            if method == "eth_call" and len(params) == 2 and isinstance(params[0], dict):
                call = params[0]
                data = call.get("data", "")
                number = rpc_height(params[1], head)
                if call.get("to") == asset.token and 0 <= number <= head:
                    if data == "0x313ce567":
                        return hex(asset.decimals)
                    if re.fullmatch(r"0x70a082310{24}[0-9a-f]{40}", data):
                        return hex(self.balance_units(network, "0x" + data[-40:], number))
            if method == "eth_getCode" and len(params) == 2:
                evm_address(params[0])
                if 0 <= rpc_height(params[1], head) <= head:
                    return "0x"
            if method == "eth_getLogs" and len(params) == 1 and isinstance(params[0], dict):
                query = params[0]
                topics = query.get("topics", [])
                if (query.get("address") != asset.token or not isinstance(topics, list) or len(topics) != 3
                        or topics[:2] != [TRANSFER_TOPIC, None] or not isinstance(topics[2], list)):
                    raise ValueError("Expected USDT Transfer logs filtered by recipient")
                start, end = rpc_height(query.get("fromBlock"), head), rpc_height(query.get("toBlock"), head)
                return [log for deposit in self.deposits.values()
                        if deposit.network == network and deposit.scan and start <= deposit.block_height <= min(end, head)
                        if address_topic(deposit.address) in topics[2] and (log := deposit.log()) is not None]
            if method == "eth_getTransactionReceipt" and len(params) == 1 and isinstance(params[0], str):
                txid = params[0].lower()
                deposit = self.deposits_by_txid.get((network, txid))
                if deposit is not None:
                    deposit.proof_requests += 1
                    if deposit.proof == "unavailable":
                        raise ConnectionError("Simulated receipt RPC outage")
                    if deposit.block_height > head or (log := deposit.log()) is None:
                        return None
                    return receipt(log)
                if network == "BEP20":
                    for payout in self.payouts.values():
                        if payout.status == 6 and payout.txid == txid and payout.confirmations:
                            units = amount_units(payout.amount, asset.decimals)
                            return receipt(transfer_log(network, payout.block_height, txid, SENDER, payout.address, units))
                return None
        raise ValueError("Unsupported local EVM RPC method or parameters")

    def deliver(self, path, payload):
        # HTTPConnection connects to the fixed local Java port without proxies or redirects.
        connection = HTTPConnection(LOOPBACK, self.java_port, timeout=5)
        try:
            connection.request("POST", path, json.dumps(payload), {"Content-Type": "application/json"})
            response = connection.getresponse()
            return response.status, response.read(1024).decode(errors="replace")
        finally:
            connection.close()


def payout_key(value):
    if not isinstance(value, str) or not value.strip() or len(value) > 128:
        raise ValueError("A provider request key of 1 to 128 characters is required")
    return value


def evm_address(value):
    if not isinstance(value, str) or not ADDRESS_RE.fullmatch(value):
        raise ValueError("A hexadecimal EVM address is required")
    return value.lower()


def network_name(fields):
    network = fields.get("network", "BEP20")
    if network not in ("BEP20", "ERC20"):
        raise ValueError("Network must be BEP20 or ERC20")
    return network


def provider_network(chain_id):
    for network, asset in NETWORKS.items():
        if chain_id == asset.chain_id:
            return network
    raise ValueError("Unsupported provider chain ID")


def rpc_height(value, head):
    if value == "latest":
        return head
    if not isinstance(value, str) or not re.fullmatch(r"0x[0-9a-f]{1,16}", value):
        raise ValueError("Expected a local block height")
    return int(value, 16)


class Handler(BaseHTTPRequestHandler):
    def reply(self, status, data):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        expected = "Bearer " + self.server.sim.control_token
        return secrets.compare_digest(self.headers.get("Authorization", "").encode(), expected.encode())

    def do_GET(self):
        if self.path not in ("/control/payouts", "/control/deposits", "/control/chain"):
            self.reply(404, {"error": "Unknown route"})
            return
        if not self.authorized():
            self.reply(403, {"error": "Invalid local control token"})
            return
        sim = self.server.sim
        if self.path == "/control/chain":
            self.reply(200, sim.chain_status())
            return
        with sim.lock:
            if self.path == "/control/payouts":
                result = {"payouts": [sim.status(payout) for payout in sim.payouts.values()]}
            else:
                result = {"deposits": [sim.deposit_status(deposit) for deposit in sim.deposits.values()]}
        self.reply(200, result)

    def do_POST(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("A JSON object of at most 16384 bytes is required")
            fields = json.loads(self.rfile.read(length))
            if not isinstance(fields, dict):
                raise ValueError("A JSON object is required")
            self.post(fields)
        except KeyError as error:
            self.reply(404, {"error": error.args[0]})
        except ValueError as error:
            self.reply(400, {"error": str(error)})

    def post(self, fields):
        sim = self.server.sim
        if self.path.startswith("/control/"):
            if not self.authorized():
                self.reply(403, {"error": "Invalid local control token"})
                return
            if self.path == "/control/payouts":
                self.reply(200, sim.configure(fields))
                return
            if self.path == "/control/deposits":
                self.reply(200, sim.configure_deposit(fields))
                return
            if self.path == "/control/chain":
                self.reply(200, sim.chain_status(fields))
                return
            if self.path == "/control/callback":
                data, callback_path = sim.configure(fields, send_callback=True), CALLBACK_PATH
            elif self.path == "/control/deposit-callback":
                data, callback_path = sim.deposit_callback(fields), DEPOSIT_PATH
            else:
                raise KeyError("Unknown route")
            try:
                status, body = sim.deliver(callback_path, data)
            except (OSError, HTTPException) as error:
                self.reply(502, {"error": str(error), "cid": data["cid"]})
                return
            accepted = status == 200 and body.strip() == "success"
            self.reply(200 if accepted else 409, {"callbackStatus": status, "callbackBody": body, "cid": data["cid"]})
            return
        if self.path in ("/rpc", "/rpc/erc20"):
            network = "BEP20" if self.path == "/rpc" else "ERC20"
            response = {"jsonrpc": "2.0", "id": fields.get("id")}
            params = fields.get("params", [])
            try:
                if fields.get("jsonrpc") != "2.0" or not isinstance(params, list):
                    raise ValueError("Expected a JSON-RPC 2.0 request with array parameters")
                response["result"] = sim.rpc(network, fields.get("method"), params)
            except ConnectionError as error:
                self.reply(503, {"error": str(error)})
                return
            except (TypeError, ValueError) as error:
                response["error"] = {"code": -32602, "message": str(error)}
            self.reply(200, response)
            return
        address_routes = ("/api/v1/address/create", "/api/v1/address/inner", "/api/v1/address/legal",
                          "/api/v1/sub_address_balance")
        if self.path not in ("/api/v1/coins", "/api/v1/payout", "/api/v1/payout/query", "/api/v1/trade/page") + address_routes:
            raise KeyError("Unknown route")
        supplied = fields.get("sign")
        if (fields.get("pid") != sim.project_id or not isinstance(supplied, str)
                or any(type(value) not in (str, int) for value in fields.values())
                or not secrets.compare_digest(supplied.encode(), signature(sim.api_key, fields).encode())):
            self.reply(403, {"error": "Invalid Cregis project or signature"})
            return
        if self.path == "/api/v1/payout":
            cid, drop, duplicate = sim.create(fields)
            if drop:
                self.log_message("Stored payout CID %s and dropped its create response", cid)
                self.close_connection = True
                return
            if duplicate:
                self.reply(200, {"code": "E0009"})
                return
            data = {"cid": cid}
        elif self.path == "/api/v1/payout/query":
            cid = fields.get("cid")
            if type(cid) is not int:
                raise ValueError("An integer CID is required")
            with sim.lock:
                payout = sim.by_cid.get(cid)
                if payout is None:
                    raise KeyError("Unknown CID")
                payout.query_requests += 1
                data = payout.snapshot(sim.project_id)
        elif self.path == "/api/v1/trade/page":
            data = sim.deposit_trade_page(fields)
        elif self.path in address_routes:
            data = sim.address_api(self.path, fields)
        else:
            data = {"payout_coins": [{"coin_name": "USDT", "chain_id": CHAIN_ID, "token_id": TOKEN}],
                    "address_coins": [dict(coin_name="USDT", chain_id=asset.chain_id, token_id=asset.token)
                                      for asset in NETWORKS.values()]}
        self.reply(200, {"code": "00000", "data": data})


def require_isolated_environment():
    if os.environ.get("NEXION_LOCAL_PAYMENT_SIMULATOR") != "1":
        raise ValueError("Set NEXION_LOCAL_PAYMENT_SIMULATOR=1 for an isolated local backend")
    allowed_profiles = {"", "dev", "local"}
    for name in ("SPRING_PROFILES_ACTIVE", "SPRING_PROFILES_INCLUDE", "NEXION_DEPLOYMENT_ENV"):
        selected = os.environ.get(name, "").lower().split(",")
        if any(profile.strip() not in allowed_profiles for profile in selected):
            raise ValueError(f"Refusing a non-local environment in {name}")
    if os.environ.get("NEXION_DEPLOYMENT_PUBLIC_TEST", "").strip().lower() not in ("", "false", "0"):
        raise ValueError("Refusing the shared TEST environment")
    if os.environ.get("JENKINS_URL"):
        raise ValueError("Refusing Jenkins")
    for name in ("NEXION_DB_URL", "SPRING_DATASOURCE_URL"):
        value = os.environ.get(name)
        if value and urlsplit(value.removeprefix("jdbc:")).hostname not in (LOOPBACK, "localhost", "::1"):
            raise ValueError(f"Refusing a non-loopback database in {name}")
    for name in ("NEXION_CREGIS_BASE_URL", "NEXION_CREGIS_CALLBACK_BASE_URL", "NEXION_CREGIS_BSC_RPC_URL",
                 "NEXION_CREGIS_BSC_REVIEW_RECEIPT_RPC_URL", "NEXION_CREGIS_BSC_REFUND_ARCHIVE_RPC_URL",
                 "NEXION_CREGIS_ETHEREUM_RPC_URL", "NEXION_CREGIS_ETHEREUM_HISTORY_RPC_URL", "NEXION_CREGIS_TRON_RPC_URL"):
        value = os.environ.get(name)
        if value and urlsplit(value).hostname != LOOPBACK:
            raise ValueError(f"Refusing a non-loopback provider configuration in {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-dir", required=True, type=Path, help="existing directory outside this checkout")
    parser.add_argument("--port", type=int, default=18441, help="loopback HTTPS provider port")
    parser.add_argument("--java-port", required=True, type=int, help="loopback Java HTTP callback port")
    parser.add_argument("--openssl", help="path to OpenSSL 1.1.1 or newer")
    args = parser.parse_args()
    try:
        require_isolated_environment()
        runtime = args.runtime_dir.resolve(strict=True)
        repository = Path(__file__).resolve().parents[2]
        if not runtime.is_dir() or runtime.is_relative_to(repository):
            raise ValueError("Use an existing runtime directory outside this checkout")
        if not (1024 <= args.port <= 65535 and 1024 <= args.java_port <= 65535 and args.port != args.java_port):
            raise ValueError("Use two different local ports between 1024 and 65535")
        openssl = args.openssl or shutil.which("openssl")
        if openssl is None and os.name == "nt" and (git := shutil.which("git")):
            git_openssl = Path(git).parent.parent / "usr" / "bin" / "openssl.exe"
            if git_openssl.is_file():
                openssl = str(git_openssl)
        if openssl is None:
            raise ValueError("Install OpenSSL or pass its path via --openssl")
    except (OSError, ValueError) as error:
        parser.error(str(error))

    base_url = f"https://{LOOPBACK}:{args.port}"
    with TemporaryDirectory(prefix="cregis-local-", dir=runtime) as directory:
        certificate = Path(directory) / "loopback.pem"
        private_key = Path(directory) / "loopback.key"
        settings = Path(directory) / "settings.json"
        subprocess.run([openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256", "-days", "2",
                        "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", str(private_key), "-out", str(certificate)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        keys = dict(projectId=secrets.randbelow(999_999_999) + 1, apiKey=secrets.token_hex(32),
                    controlToken=secrets.token_hex(32))
        settings.write_text(json.dumps(keys), encoding="utf-8")
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(certificate, private_key)
        with ThreadingHTTPServer((LOOPBACK, args.port), Handler) as server:
            server.sim = Simulator(base_url, args.java_port, keys["projectId"], keys["apiKey"], keys["controlToken"])
            server.socket = context.wrap_socket(server.socket, server_side=True)
            print(json.dumps(dict(baseUrl=base_url, callbackBaseUrl=base_url + CALLBACK_BASE,
                                  rpcUrl=base_url + "/rpc", erc20RpcUrl=base_url + "/rpc/erc20",
                                  certificate=str(certificate), settings=str(settings))), flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass


if __name__ == "__main__":
    main()
