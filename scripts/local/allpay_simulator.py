#!/usr/bin/env python3
"""Run the AllPay D2 and D1 simulator against an isolated local Java backend."""

import argparse
import hashlib
import hmac
import http.client
import json
import os
import re
import secrets
import ssl
import threading
from dataclasses import asdict, dataclass, replace
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import count
from pathlib import Path
from urllib.parse import parse_qsl, urlencode, urlsplit


LOOPBACK = "127.0.0.1"
PROVIDER = "payment.allapay.com:443"
CALLBACK_PREFIX = "/openapi/v1/payments/allpay"
PAYOUT_STATUSES = {"pending": "0", "paid": "1", "failed": "2"}


def signature(fields, key):
    canonical = "&".join(f"{name}={value}" for name, value in sorted(fields.items())
                         if value and name not in {"sign", "signType", "sign_type"})
    return hashlib.md5(f"{canonical}&key={key}".encode()).hexdigest()


def signed(fields, key):
    fields["signType"] = "MD5"
    fields["sign"] = signature(fields, key)
    return fields


class RequestError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


@dataclass(frozen=True)
class Order:
    rail: str
    merchant_order_id: str
    provider_order_id: str
    amount: str
    created_at: str
    status: str = "pending"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, data):
        payload = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def body(self, content_type):
        if self.headers.get_content_type() != content_type:
            raise RequestError(415, f"expected {content_type}")
        length = self.headers.get("Content-Length", "")
        if not re.fullmatch(r"[0-9]{1,5}", length) or not 0 < int(length) <= 16384:
            raise RequestError(400, "invalid request length")
        return self.rfile.read(int(length)).decode()


def payout_fields(order, merchant_field, order_field, merchant):
    return {merchant_field: merchant, order_field: order.merchant_order_id,
            "tradeNo": order.provider_order_id, "transferAmount": order.amount,
            "tradeResult": PAYOUT_STATUSES[order.status], "applyDate": order.created_at,
            "respCode": "SUCCESS"}


class ProviderHandler(Handler):
    def do_POST(self):
        try:
            self.provider_request()
        except RequestError as error:
            self.reply(error.status, {"error": str(error)})
        except ValueError:
            self.reply(400, {"error": "invalid form"})

    def provider_request(self):
        if self.path not in {"/pay/transfer", "/query/transfer", "/pay/web"}:
            raise RequestError(404, "unknown AllPay route")
        form = parse_qsl(self.body("application/x-www-form-urlencoded"), keep_blank_values=True,
                         strict_parsing=True, errors="strict")
        fields = dict(form)
        rail = "pay-in" if self.path == "/pay/web" else "payout"
        merchant, key = self.server.credentials[rail]
        submitted_sign = fields.get("sign", "")
        if (len(fields) != len(form) or fields.get("mch_id") != merchant or fields.get("sign_type") != "MD5"
                or not re.fullmatch(r"[a-fA-F0-9]{32}", submitted_sign)
                or not hmac.compare_digest(submitted_sign.lower(), signature(fields, key))):
            raise RequestError(403, "invalid AllPay request signature or merchant")

        payout = rail == "payout"
        number = fields.get("mch_transferId" if payout else "mch_order_no", "")
        pattern = r"WD-[A-Za-z0-9]{1,60}" if payout else r"PPI-[A-Za-z0-9_-]{1,60}"
        if not re.fullmatch(pattern, number):
            raise RequestError(400, "expected a D2 withdrawal or D1 purchase order number")
        order_key = (rail, number)
        if self.path == "/query/transfer":
            with self.server.orders_lock:
                order = self.server.orders.get(order_key)
            if order is None:
                raise RequestError(404, "unknown payout order")
            result = payout_fields(order, "mchId", "mchTransferId", merchant)
        else:
            order = self.create_order(order_key, fields)
            if payout:
                result = payout_fields(order, "mchId", "merTransferId", merchant)
            else:
                result = {"respCode": "SUCCESS", "tradeResult": "1", "mchId": merchant,
                          "mchOrderNo": number, "orderNo": order.provider_order_id,
                          "oriAmount": order.amount, "tradeAmount": order.amount,
                          # Java requires this host. Payment is triggered by the local control API.
                          "payInfo": f"https://s.xpay.pw/.well-known/uvel-local-allpay/{order.provider_order_id}"}
        self.reply(200, signed(result, key))

    def create_order(self, order_key, fields):
        rail, number = order_key
        payout = rail == "payout"
        amount = fields.get("transfer_amount" if payout else "trade_amount", "")
        pattern = r"[0-9]{1,18}" if payout else r"[0-9]{1,18}(\.[0-9]{1,2})?"
        if not re.fullmatch(pattern, amount) or Decimal(amount) <= 0:
            raise RequestError(400, "invalid VND amount")
        created_at = fields.get("apply_date" if payout else "order_date", "")
        if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}", created_at):
            raise RequestError(400, "invalid AllPay order date")
        callback = fields.get("back_url" if payout else "notify_url")
        callback_path = f"{CALLBACK_PREFIX}/{rail}/callback"
        if callback not in {f"https://{LOOPBACK}{callback_path}", f"https://{LOOPBACK}:443{callback_path}"}:
            raise RequestError(400, "the advertised Java callback must be the corresponding loopback route")
        if not payout and fields.get("pay_type") != "020":
            raise RequestError(400, "expected a D1 bank card payment")

        with self.server.orders_lock:
            order = self.server.orders.get(order_key)
            if order is None:
                # ponytail: in-memory orders, restart with a fresh isolated Java run.
                order = Order(rail, number, str(next(self.server.provider_ids)), amount, created_at)
                self.server.orders[order_key] = order
            if Decimal(order.amount) != Decimal(amount):
                raise RequestError(409, "same AllPay order number with a different amount")
        return order


class ControlHandler(Handler):
    def do_CONNECT(self):
        if self.path != PROVIDER:
            self.reply(403, {"error": "only the AllPay TLS tunnel is available"})
            return
        self.send_response(200, "Connection Established")
        self.end_headers()
        self.wfile.flush()
        self.close_connection = True
        self.connection.settimeout(15)
        try:
            with self.server.tls.wrap_socket(self.connection, server_side=True) as tls:
                ProviderHandler(tls, self.client_address, self.server)
        except (ssl.SSLError, ConnectionError, TimeoutError):
            # A failed or abandoned tunnel has no upstream to retry against.
            return

    def do_GET(self):
        self.control_request()

    def do_POST(self):
        self.control_request()

    def control_request(self):
        try:
            self.run_control()
        except RequestError as error:
            self.reply(error.status, {"error": str(error)})
        except ValueError:
            self.reply(400, {"error": "invalid JSON"})

    def run_control(self):
        host = f"{LOOPBACK}:{self.server.server_port}"
        if self.headers.get("Host") != host:
            raise RequestError(403, "control requests must use the loopback address")
        auth = self.headers.get("Authorization", "").encode()
        if not hmac.compare_digest(auth, self.server.control_auth):
            raise RequestError(401, "invalid control token")

        if self.command == "GET" and self.path == "/orders":
            with self.server.orders_lock:
                orders = list(self.server.orders.values())
            self.reply(200, {"orders": [asdict(order) for order in orders]})
            return
        route = re.fullmatch(r"/orders/(payout|pay-in)/([A-Za-z0-9_-]{1,64})(/status)?", self.path)
        if not route or (self.command == "POST") != bool(route[3]):
            raise RequestError(404, "unknown simulator control route")
        rail, number, _ = route.groups()
        update = self.command == "POST"
        if update:
            command = json.loads(self.body("application/json"))
            allowed = {"failed", "paid"} if rail == "payout" else {"paid"}
            if (not isinstance(command, dict) or not isinstance(command.get("status"), str)
                    or command["status"] not in allowed or not isinstance(command.get("notify", False), bool)
                    or command.keys() - {"status", "notify"}):
                raise RequestError(400, "expected a supported status and optional boolean notify")
        order_key = (rail, number)
        with self.server.orders_lock:
            order = self.server.orders.get(order_key)
            if order is None:
                raise RequestError(404, "unknown simulator order")
            if update:
                order = replace(order, status=command["status"])
                self.server.orders[order_key] = order
        result = asdict(order)
        status = 200
        if update and command.get("notify", False):
            receipt = self.notify(order)
            result["callback"] = receipt
            if receipt["status"] != 200 or receipt["body"].strip() != "success":
                status = 502
        self.reply(status, result)

    def notify(self, order):
        merchant, key = self.server.credentials[order.rail]
        if order.rail == "payout":
            form = payout_fields(order, "merNo", "merTransferId", merchant)
            form["version"] = "1.0"
        else:
            form = {"mchId": merchant, "mchOrderNo": order.merchant_order_id,
                    "orderNo": order.provider_order_id, "orderDate": order.created_at,
                    "tradeResult": "1", "oriAmount": order.amount, "amount": order.amount}
        callback = f"{CALLBACK_PREFIX}/{order.rail}/callback"
        # Fixed host and route, with no proxy lookup or redirects.
        connection = http.client.HTTPConnection(LOOPBACK, self.server.java_port, timeout=20)
        try:
            connection.request("POST", callback, urlencode(signed(form, key)),
                               {"Content-Type": "application/x-www-form-urlencoded"})
            response = connection.getresponse()
            return {"status": response.status, "body": response.read(4096).decode(errors="replace")}
        except (OSError, http.client.HTTPException):
            return {"status": None, "body": "local Java callback unavailable"}
        finally:
            connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18376, help="loopback proxy and control port")
    parser.add_argument("--java-port", type=int, required=True, help="isolated Java HTTP callback port")
    parser.add_argument("--cert", required=True, type=Path, help="TLS certificate PEM for payment.allapay.com")
    parser.add_argument("--key", required=True, type=Path, help="TLS private key PEM")
    args = parser.parse_args()

    if os.getenv("NEXION_LOCAL_PAYMENT_SIMULATOR") != "1":
        parser.error("set NEXION_LOCAL_PAYMENT_SIMULATOR=1 for an isolated local run")
    for name in ("SPRING_PROFILES_ACTIVE", "SPRING_PROFILES_INCLUDE", "NEXION_DEPLOYMENT_ENV"):
        profiles = {profile.strip() for profile in os.getenv(name, "").lower().split(",")}
        if profiles - {"", "dev", "local"}:
            parser.error(f"refusing a non-local environment in {name}")
    if os.getenv("NEXION_DEPLOYMENT_PUBLIC_TEST", "").strip().lower() not in {"", "false", "0"}:
        parser.error("public TEST is forbidden")
    if os.getenv("JENKINS_URL"):
        parser.error("Jenkins is forbidden")
    for name in ("NEXION_DB_URL", "SPRING_DATASOURCE_URL"):
        value = os.getenv(name)
        if value and urlsplit(value.removeprefix("jdbc:")).hostname not in {LOOPBACK, "localhost", "::1"}:
            parser.error(f"refusing a non-loopback database in {name}")
    checkout = Path(__file__).resolve().parents[2]
    if any(path.resolve().is_relative_to(checkout) for path in (args.cert, args.key)):
        parser.error("store the TLS certificate and private key outside this checkout")
    if not (1 <= args.port <= 65535 and 1 <= args.java_port <= 65535 and args.java_port != args.port):
        parser.error("choose different valid ports for the simulator and local Java")
    token = os.getenv("NEXION_LOCAL_PAYMENT_CONTROL_TOKEN", "")
    if not re.fullmatch(r"[A-Za-z0-9_-]{24,}", token):
        parser.error("set NEXION_LOCAL_PAYMENT_CONTROL_TOKEN to a fresh random token (24+ URL-safe characters)")
    credentials = {}
    for rail, merchant_var, key_var in (
        ("payout", "NEXION_ALLPAY_PAYOUT_MERCHANT_ID", "NEXION_ALLPAY_PAYOUT_KEY"),
        ("pay-in", "NEXION_ALLPAY_MERCHANT_ID", "NEXION_ALLPAY_PAY_IN_KEY"),
    ):
        merchant, key = os.getenv(merchant_var, ""), os.getenv(key_var, "")
        if not re.fullmatch(r"[0-9]{9}", merchant) or not key.strip():
            parser.error(f"set {merchant_var} and {key_var} for the isolated local run")
        credentials[rail] = (merchant, key)

    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(args.cert, args.key)
    with ThreadingHTTPServer((LOOPBACK, args.port), ControlHandler) as server:
        server.tls = tls
        server.credentials = credentials
        server.java_port = args.java_port
        server.control_auth = f"Bearer {token}".encode()
        server.orders = {}
        server.orders_lock = threading.Lock()
        server.provider_ids = count(10**17 + secrets.randbelow(10**17))
        print(f"AllPay simulator listening on {LOOPBACK}:{args.port}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
