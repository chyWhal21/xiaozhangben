"""P1 SQL 等价验证：使用 Python sqlite3，不代表 Android App 真机测试。"""
from __future__ import annotations

import sqlite3

OLD_SCHEMA = """
CREATE TABLE accounts (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, type TEXT NOT NULL,
    initBalance INTEGER NOT NULL, sort INTEGER NOT NULL,
    createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL);
CREATE TABLE categories (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, icon TEXT NOT NULL, kind TEXT NOT NULL,
    preset INTEGER NOT NULL, sort INTEGER NOT NULL,
    createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL);
CREATE TABLE transactions (
    id TEXT PRIMARY KEY, kind TEXT NOT NULL, amount INTEGER NOT NULL,
    categoryId TEXT NOT NULL, fromAccountId TEXT NOT NULL, toAccountId TEXT NOT NULL,
    date TEXT NOT NULL, note TEXT NOT NULL,
    createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL);
CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
"""

checks = 0


def check(condition: bool, message: str) -> None:
    global checks
    if not condition:
        raise AssertionError(message)
    checks += 1
    print(f"[通过] {message}")


def columns(db: sqlite3.Connection, table: str) -> list[str]:
    return [row[1] for row in db.execute(f"PRAGMA table_info({table})")]


def migrate(db: sqlite3.Connection, fail_after_alter: bool = False) -> None:
    db.execute("BEGIN")
    try:
        db.execute("""CREATE TABLE IF NOT EXISTS ledgers (
            id TEXT PRIMARY KEY, name TEXT NOT NULL, isDefault INTEGER NOT NULL,
            sort INTEGER NOT NULL, createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL)""")
        if "ledgerId" not in columns(db, "transactions"):
            db.execute("ALTER TABLE transactions ADD COLUMN ledgerId TEXT NOT NULL DEFAULT ''")
        if "sort" not in columns(db, "transactions"):
            db.execute("ALTER TABLE transactions ADD COLUMN sort INTEGER NOT NULL DEFAULT 0")
        if fail_after_alter:
            raise RuntimeError("模拟迁移中断")
        if db.execute("SELECT COUNT(*) FROM ledgers").fetchone()[0] == 0:
            now = "2026-12-01T00:00:00.000Z"
            db.execute(
                "INSERT INTO ledgers VALUES (?,?,?,?,?,?)",
                ("book_default", "日常账本", 1, 0, now, now),
            )
        defaults = db.execute("SELECT id FROM ledgers WHERE isDefault=1 ORDER BY sort,createdAt").fetchall()
        if len(defaults) != 1:
            selected = defaults[0][0] if defaults else db.execute(
                "SELECT id FROM ledgers ORDER BY sort,createdAt LIMIT 1"
            ).fetchone()[0]
            db.execute("UPDATE ledgers SET isDefault=0")
            db.execute("UPDATE ledgers SET isDefault=1 WHERE id=?", (selected,))
        db.execute("UPDATE transactions SET ledgerId='book_default' WHERE ledgerId=''")
        db.commit()
    except Exception:
        db.rollback()
        raise


def balance(rows: list[tuple], account_id: str, initial: int) -> int:
    result = initial
    for row in rows:
        _, kind, amount, from_id, to_id = row
        if kind == "expense" and from_id == account_id:
            result -= amount
        elif kind == "income" and from_id == account_id:
            result += amount
        elif kind == "transfer":
            if from_id == account_id:
                result -= amount
            if to_id == account_id:
                result += amount
    return result


def old_balance_rows(db: sqlite3.Connection) -> list[tuple]:
    return list(db.execute(
        "SELECT id,kind,amount,fromAccountId,toAccountId FROM transactions ORDER BY id"
    ))


def new_balance_rows(db: sqlite3.Connection) -> list[tuple]:
    return list(db.execute(
        "SELECT id,kind,amount,fromAccountId,toAccountId FROM transactions ORDER BY id"
    ))


def main() -> None:
    db = sqlite3.connect(":memory:")
    db.executescript(OLD_SCHEMA)
    now = "2026-11-01T00:00:00.000Z"
    db.executemany(
        "INSERT INTO accounts VALUES (?,?,?,?,?,?,?)",
        [
            ("acc_cash", "现金", "cash", 100000, 0, now, now),
            ("acc_card", "储蓄卡", "card", 500000, 1, now, now),
        ],
    )
    db.execute("INSERT INTO categories VALUES (?,?,?,?,?,?,?,?)", (
        "cat_expense_0", "餐饮", "🍜", "expense", 1, 0, now, now
    ))
    tx_rows = [
        ("t_expense", "expense", 123456, "cat_expense_0", "acc_cash", "", "2026-11-03", "大额", now, now),
        ("t_income", "income", 30000, "cat_expense_0", "acc_card", "", "2026-11-04", "收入", now, now),
        ("t_transfer", "transfer", 20000, "", "acc_card", "acc_cash", "2026-11-05", "转账", now, now),
    ]
    db.executemany("INSERT INTO transactions VALUES (?,?,?,?,?,?,?,?,?,?)", tx_rows)
    db.commit()

    before_rows = old_balance_rows(db)
    before_cash = balance(before_rows, "acc_cash", 100000)
    before_card = balance(before_rows, "acc_card", 500000)

    # 中断必须回连 DDL 一起滚，不能留下半完成结构。
    try:
        migrate(db, fail_after_alter=True)
    except RuntimeError:
        pass
    else:
        raise AssertionError("模拟中断没有抛出")
    check("ledgerId" not in columns(db, "transactions"), "迁移中断后新增列回滚")
    check("ledgers" not in [r[0] for r in db.execute(
        "SELECT name FROM sqlite_master WHERE type='table'"
    )], "迁移中断后新增表回滚")

    migrate(db)
    check(columns(db, "transactions")[-2:] == ["ledgerId", "sort"], "旧库幂等补入两个新列")
    check(db.execute("SELECT COUNT(*) FROM ledgers").fetchone()[0] == 1, "升级后恰有一个账本")
    check(db.execute("SELECT COUNT(*) FROM ledgers WHERE id='book_default' AND isDefault=1").fetchone()[0] == 1,
          "固定默认账本已建立")
    check(db.execute("SELECT COUNT(*) FROM transactions WHERE ledgerId='book_default' AND sort=0").fetchone()[0] == 3,
          "全部旧流水归入默认账本且未改变排序")
    check(list(db.execute(
        "SELECT id,kind,amount,categoryId,fromAccountId,toAccountId,date,note,createdAt,updatedAt FROM transactions ORDER BY id"
    )) == sorted(tx_rows), "旧流水十个原始字段逐值不变")
    after_rows = new_balance_rows(db)
    check(balance(after_rows, "acc_cash", 100000) == before_cash, "现金余额升级前后一致")
    check(balance(after_rows, "acc_card", 500000) == before_card, "银行卡余额升级前后一致")
    check(balance(after_rows, "acc_cash", 100000) + balance(after_rows, "acc_card", 500000)
          == before_cash + before_card, "总资产升级前后一致")

    migrate(db)
    migrate(db)
    check(db.execute("SELECT COUNT(*) FROM ledgers").fetchone()[0] == 1, "连续三次迁移不重复插入默认账本")
    check(db.execute("SELECT COUNT(*) FROM transactions").fetchone()[0] == 3, "连续迁移不重复或删除流水")

    # 删除已非默认的空 book_default 后，seed 不应因表内仍有其他账本而重建它。
    db.execute("INSERT INTO ledgers VALUES ('book_trip','旅游账本',0,1,?,?)", (now, now))
    db.execute("UPDATE ledgers SET isDefault=0")
    db.execute("UPDATE ledgers SET isDefault=1 WHERE id='book_trip'")
    db.execute("DELETE FROM transactions")
    db.execute("DELETE FROM ledgers WHERE id='book_default'")
    db.commit()
    migrate(db)
    check(db.execute("SELECT COUNT(*) FROM ledgers WHERE id='book_default'").fetchone()[0] == 0,
          "非默认空账本删除后重启不被重建")
    check(db.execute("SELECT COUNT(*) FROM ledgers WHERE isDefault=1").fetchone()[0] == 1,
          "自愈后仍恰好一个默认账本")

    print(f"\nSQL 等价验证全部通过：{checks} 项。未运行 Android App，不能替代真机升级验收。")


if __name__ == "__main__":
    main()
