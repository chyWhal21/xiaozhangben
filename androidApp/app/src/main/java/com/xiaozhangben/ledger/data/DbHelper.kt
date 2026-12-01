package com.xiaozhangben.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/*
 * SQLite 数据层：数据库版本保持 1。
 * 新装直接建全 7 张表；旧库由 Ledger.ensureSchema() 幂等补齐。
 */
class DbHelper(context: Context) : SQLiteOpenHelper(context, "xiaozhangben.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE accounts (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, type TEXT NOT NULL, " +
                "initBalance INTEGER NOT NULL, sort INTEGER NOT NULL, " +
                "createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE categories (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, icon TEXT NOT NULL, kind TEXT NOT NULL, " +
                "preset INTEGER NOT NULL, sort INTEGER NOT NULL, " +
                "createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE transactions (" +
                "id TEXT PRIMARY KEY, kind TEXT NOT NULL, amount INTEGER NOT NULL, " +
                "categoryId TEXT NOT NULL, fromAccountId TEXT NOT NULL, toAccountId TEXT NOT NULL, " +
                "date TEXT NOT NULL, note TEXT NOT NULL, " +
                "createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL, " +
                "ledgerId TEXT NOT NULL DEFAULT '', sort INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE ledgers (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, isDefault INTEGER NOT NULL, " +
                "sort INTEGER NOT NULL, createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE settings (" +
                "key TEXT PRIMARY KEY, value TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE syncHistory (" +
                "id TEXT PRIMARY KEY, at TEXT NOT NULL, direction TEXT NOT NULL, mode TEXT NOT NULL, " +
                "added INTEGER NOT NULL, updated INTEGER NOT NULL, skipped INTEGER NOT NULL, removed INTEGER NOT NULL, " +
                "deviceId TEXT NOT NULL, exportedAt TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE autoBackups (" +
                "id TEXT PRIMARY KEY, at TEXT NOT NULL, checksum TEXT NOT NULL, data TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 预留跨版本迁移钩子（目前仅 v1）
    }
}
