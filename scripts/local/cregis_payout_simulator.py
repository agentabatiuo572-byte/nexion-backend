#!/usr/bin/env python3
"""Loopback Cregis BEP20 payout and BSC proof for a local Java backend."""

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
CHAIN_ID = "2510"
TOKEN = "0x55d398326f99059ff775485246999027b3197955"
CURRENCY = f"{CHAIN_ID}@{TOKEN}"
TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
SENDER_TOPIC = "0x" + "0" * 24 + "12" * 20
HEAD = 100_000
TERMINAL = {2, 4, 6, 7}


def signature(api_key, fields):
    # Cregis uses MD5 over the project key and sorted, nonempty scalar fields.
    material = api_key + "".join(
        f"{key}{value}" for key, value in sorted(fields.items())
        if key != "sign" and value is not None and value != ""
    )
    return hashlib.md5(material.encode(), usedforsecurity=False).hexdigest()


def block_hash(number):
    return "0x" + hashlib.sha256(f"local-bsc-block-{number}".encode()).hexdigest()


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


class Simulator:
    def __init__(self, base_url, java_port, project_id, api_key, control_token):
        self.callback_url = base_url + CALLBACK_PATH
        self.java_port = java_port
        self.project_id = project_id
        self.api_key = api_key
        self.control_token = control_token
        self.payouts = {}
        self.by_cid = {}
        self.plans = {}
        # Avoid reusing CIDs in a retained Java database after a simulator restart.
        self.cids = itertools.count((1 << 48) + secrets.randbits(48))
        self.lock = Lock()

    def status(self, payout):
        return payout.snapshot(self.project_id) | dict(
            createRequests=payout.create_requests, queryRequests=payout.query_requests,
            dropCreateResponse=payout.response_lost,
            confirmations=payout.confirmations if payout.status == 6 else 0,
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

    def rpc(self, method, params):
        if method == "eth_chainId" and not params:
            return "0x38"
        if method == "eth_blockNumber" and not params:
            return hex(HEAD)
        if method == "eth_getBlockByNumber" and len(params) == 2:
            number = HEAD if params[0] == "latest" else int(params[0], 16)
            if 0 <= number <= HEAD:
                return dict(number=hex(number), hash=block_hash(number), timestamp=hex(int(time.time())))
            return None
        if method == "eth_call" and params == [{"to": TOKEN, "data": "0x313ce567"}, "latest"]:
            return "0x12"
        if method == "eth_getTransactionReceipt" and len(params) == 1 and isinstance(params[0], str):
            with self.lock:
                for payout in self.payouts.values():
                    if payout.status != 6 or payout.txid != params[0].lower() or not payout.confirmations:
                        continue
                    number = HEAD - payout.confirmations + 1
                    block = dict(blockNumber=hex(number), blockHash=block_hash(number), transactionHash=payout.txid)
                    whole, _, fraction = payout.amount.partition(".")
                    units = int(whole + fraction.ljust(18, "0"))
                    transfer = dict(**block, address=TOKEN, logIndex="0x0",
                                    topics=[TRANSFER_TOPIC, SENDER_TOPIC, "0x" + "0" * 24 + payout.address[2:]],
                                    data=f"0x{units:064x}")
                    return dict(**block, status="0x1", logs=[transfer])
            return None
        raise ValueError("Unsupported local BSC RPC method or parameters")

    def deliver(self, payload):
        # HTTPConnection connects to the fixed local Java port without proxies or redirects.
        connection = HTTPConnection(LOOPBACK, self.java_port, timeout=5)
        try:
            connection.request("POST", CALLBACK_PATH, json.dumps(payload), {"Content-Type": "application/json"})
            response = connection.getresponse()
            return response.status, response.read(1024).decode(errors="replace")
        finally:
            connection.close()


def payout_key(value):
    if not isinstance(value, str) or not value.strip() or len(value) > 128:
        raise ValueError("A provider request key of 1 to 128 characters is required")
    return value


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
        if self.path != "/control/payouts":
            self.reply(404, {"error": "Unknown route"})
            return
        if not self.authorized():
            self.reply(403, {"error": "Invalid local control token"})
            return
        sim = self.server.sim
        with sim.lock:
            payouts = [sim.status(payout) for payout in sim.payouts.values()]
        self.reply(200, {"payouts": payouts})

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
        if self.path in ("/control/payouts", "/control/callback"):
            if not self.authorized():
                self.reply(403, {"error": "Invalid local control token"})
                return
            callback = self.path == "/control/callback"
            data = sim.configure(fields, send_callback=callback)
            if not callback:
                self.reply(200, data)
                return
            try:
                status, body = sim.deliver(data)
            except (OSError, HTTPException) as error:
                self.reply(502, {"error": str(error), "cid": data["cid"]})
                return
            accepted = status == 200 and body.strip() == "success"
            self.reply(200 if accepted else 409, {"callbackStatus": status, "callbackBody": body, "cid": data["cid"]})
            return
        if self.path == "/rpc":
            response = {"jsonrpc": "2.0", "id": fields.get("id")}
            params = fields.get("params", [])
            try:
                if fields.get("jsonrpc") != "2.0" or not isinstance(params, list):
                    raise ValueError("Expected a JSON-RPC 2.0 request with array parameters")
                response["result"] = sim.rpc(fields.get("method"), params)
            except (TypeError, ValueError) as error:
                response["error"] = {"code": -32602, "message": str(error)}
            self.reply(200, response)
            return
        if self.path not in ("/api/v1/coins", "/api/v1/payout", "/api/v1/payout/query"):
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
        else:
            data = {"payout_coins": [{"coin_name": "USDT", "chain_id": CHAIN_ID, "token_id": TOKEN}],
                    "address_coins": []}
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
    for name in ("NEXION_DB_URL", "SPRING_DATASOURCE_URL"):
        value = os.environ.get(name)
        if value and urlsplit(value.removeprefix("jdbc:")).hostname not in (LOOPBACK, "localhost", "::1"):
            raise ValueError(f"Refusing a non-loopback database in {name}")
    for name in ("NEXION_CREGIS_BASE_URL", "NEXION_CREGIS_CALLBACK_BASE_URL", "NEXION_CREGIS_BSC_RPC_URL",
                 "NEXION_CREGIS_BSC_REVIEW_RECEIPT_RPC_URL"):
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
                                  rpcUrl=base_url + "/rpc", certificate=str(certificate), settings=str(settings))), flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass


if __name__ == "__main__":
    main()
