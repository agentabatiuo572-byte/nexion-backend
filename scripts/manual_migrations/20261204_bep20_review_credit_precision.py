"""Widen BEP20 review storage using the current database's support audit contract.

Run after stopping wallet writers and taking the normal database backup. Pass
the mysql executable and its connection arguments, including the database.
Use a login path or MYSQL_PWD for credentials.
"""

import json
import re
import subprocess
import sys


READER = "nx_support_fund_schema_ready_v1"
TABLES = {
    "nx_user_wallet": {"usdt_available": "NOT NULL DEFAULT 0", "cumulative_deposit_usdt": "NOT NULL DEFAULT 0",
                       "cregis_risk_held": "NOT NULL DEFAULT 0", "earnings_usdt_debited": "NOT NULL DEFAULT 0"},
    "nx_wallet_ledger": {"amount": "NOT NULL", "balance_after": "NOT NULL"},
    "nx_deposit_order": {"amount": "NOT NULL"},
    "nx_treasury_reserve_ledger": {"amount_usd": "NOT NULL DEFAULT 0"},
    "nx_support_payment_attribution": {"amount": "NOT NULL"},
    "nx_cregis_deposit_delivery": {"gross_amount": "NULL"},
    "nx_cregis_deposit_event": {"gross_amount": "NOT NULL", "net_amount": "NOT NULL"},
    "nx_cregis_exception_source": {"gross_amount": "NOT NULL"},
    "nx_cregis_deposit_incident": {"held_amount": "NOT NULL"},
    "nx_cregis_reorg_resolution": {"net_amount": "NOT NULL", "held_amount": "NOT NULL",
                                  "recovered_amount": "NOT NULL DEFAULT 0", "outstanding_debt": "NOT NULL DEFAULT 0"},
    "nx_support_wallet_journal": {"old_usdt_available": "NULL", "new_usdt_available": "NOT NULL",
                                  "old_cregis_risk_held": "NULL", "new_cregis_risk_held": "NOT NULL"},
    "nx_earnings_release_entry": {"source_debit_baseline": "NULL"},
    "nx_earnings_source_recovery": {"balance_before": "NOT NULL", "balance_after": "NOT NULL",
                                    "debit_counter_before": "NOT NULL", "source_debit_baseline": "NULL"},
}
READER_COLUMNS = ("usdt_available", "cregis_risk_held", *TABLES["nx_support_wallet_journal"])


def literal(value):
    return "'" + value.replace("'", "''") + "'"


def identifier(value):
    return "`" + value.replace("`", "``") + "`"


def migrate(mysql):
    def query(sql):
        return subprocess.run(
            [*mysql, "--batch", "--skip-column-names", "--raw", "--default-character-set=utf8mb4"],
            input=sql, encoding="utf-8", stdout=subprocess.PIPE, check=True,
        ).stdout.strip()

    def grants():
        rows = query(
            "SELECT COALESCE(JSON_ARRAYAGG(JSON_ARRAY(User,Host,CAST(Proc_priv AS CHAR))),JSON_ARRAY()) "
            f"FROM mysql.procs_priv WHERE Db=DATABASE() AND Routine_name='{READER}' AND Routine_type='FUNCTION';"
        )
        return {(user, host): set(rights.split(",")) for user, host, rights in json.loads(rows)}

    def restore_grants(original, target):
        for (user, host), rights in grants().items():
            extra = rights - original.get((user, host), set())
            account = literal(user) + "@" + literal(host)
            if extra - {"Grant"}:
                query(f"REVOKE {', '.join(sorted(extra - {'Grant'}))} ON FUNCTION {target} FROM {account};")
            if "Grant" in extra:
                query(f"REVOKE GRANT OPTION ON FUNCTION {target} FROM {account};")
        current = grants()
        for (user, host), rights in original.items():
            if rights == current.get((user, host)):
                continue
            account = literal(user) + "@" + literal(host)
            grant = " WITH GRANT OPTION" if "Grant" in rights else ""
            query(f"GRANT {', '.join(sorted(rights - {'Grant'}))} ON FUNCTION {target} TO {account}{grant};")
        if grants() != original:
            raise RuntimeError("Support funds reader grants changed")

    schema = query("SELECT DATABASE();")
    if schema in ("", "NULL"):
        raise RuntimeError("Select the migration database with --database")

    pairs = [(table, column) for table, columns in TABLES.items() for column in columns]
    keys = ", ".join(f"({literal(table)},{literal(column)})" for table, column in pairs)
    storage_query = (
        "SELECT JSON_OBJECTAGG(CONCAT(TABLE_NAME,'.',COLUMN_NAME),COLUMN_TYPE) "
        "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() "
        f"AND (TABLE_NAME,COLUMN_NAME) IN ({keys});"
    )
    storage = json.loads(query(storage_query))
    target_storage = {}
    alters = []
    for table, columns in TABLES.items():
        clauses = []
        for column, attributes in columns.items():
            key = f"{table}.{column}"
            if column in {"earnings_usdt_debited", "debit_counter_before", "source_debit_baseline"}:
                integer_digits = 24
            else:
                integer_digits = 18 if table in {"nx_treasury_reserve_ledger", "nx_earnings_source_recovery"} else 12
            old, new = f"decimal({integer_digits + 6},6)", f"decimal({integer_digits + 8},8)"
            target_storage[key] = new
            if storage.get(key) == old:
                clauses.append(f"MODIFY COLUMN {identifier(column)} {new.upper()} {attributes}")
            elif storage.get(key) != new:
                raise RuntimeError(f"Unexpected column type for {key}: {storage.get(key)}")
        if clauses:
            alters.append(f"ALTER TABLE {identifier(table)} " + ", ".join(clauses) + ";")

    if alters:
        _, sql_mode, fields = query(f"SHOW CREATE FUNCTION {READER};").split("\t", 2)
        original, charset, collation, _ = fields.rsplit("\t", 3)
        if not re.fullmatch(r"[a-zA-Z0-9_]+", charset) or not re.fullmatch(r"[a-zA-Z0-9_]+", collation):
            raise RuntimeError("Unexpected support funds reader collation")
        create = original
        for column in READER_COLUMNS:
            old = f"COLUMN_NAME='{column}' AND COLUMN_TYPE='decimal(18,6)'"
            new = f"COLUMN_NAME='{column}' AND COLUMN_TYPE IN ('decimal(18,6)','decimal(20,8)')"
            if create.count(old) == 1:
                create = create.replace(old, new)
            elif create.count(new) != 1:
                raise RuntimeError(f"Unexpected support funds reader check for {column}")

        prefix = f"SET SESSION sql_mode={literal(sql_mode)};\nSET NAMES {charset} COLLATE {collation};\n"

        def create_reader(statement, before=""):
            query(prefix + before + "\nDELIMITER $$\n" + statement + "$$\nDELIMITER ;\n")

        if create != original:
            original_grants = grants()
            target = f"{identifier(schema)}.{identifier(READER)}"
            drop = f"DROP FUNCTION IF EXISTS {READER};"
            try:
                create_reader(create, drop)
                restore_grants(original_grants, target)
            except (subprocess.CalledProcessError, RuntimeError, KeyboardInterrupt):
                create_reader(original, drop)
                restore_grants(original_grants, target)
                raise
        for sql in alters:
            query(sql)

    if json.loads(query(storage_query)) != target_storage or query(f"SELECT {READER}();") != "1":
        raise RuntimeError("8-decimal storage or support funds reader is not ready")
    print(f"{schema}: {len(target_storage)} columns verified at 8 decimals; support funds reader ready")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("Usage: python 20261204_bep20_review_credit_precision.py <mysql> --database=<schema> [connection options]")
    migrate(sys.argv[1:])
