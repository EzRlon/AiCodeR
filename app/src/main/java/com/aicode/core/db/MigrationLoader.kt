package com.aicode.core.db

import android.content.Context
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aicode.core.util.FileLogger

class FileMigration(
    val version: Int,
    val scriptName: String,
    val sqlStatements: List<String>
) : Migration(version - 1, version) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 整段迁移包在事务里：任一条语句失败整体回滚，避免留半迁移状态
        db.beginTransaction()
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS migration_history (" +
                        "version INTEGER PRIMARY KEY, " +
                        "script_name TEXT, " +
                        "executed_at INTEGER)"
            )
            for (sql in sqlStatements) {
                db.execSQL(sql)
            }
            db.execSQL(
                // OR REPLACE：非正常降级（旧版 fallbackToDestructiveMigration 只 DROP Room 实体表、
                // 按旧 schema 重建并把 user_version 置回旧值，migration_history 不是实体表因而留存）
                // 会让同一版本被重放，普通 INSERT 撞 version 主键。记录以最后一次执行为准。
                "INSERT OR REPLACE INTO migration_history (version, script_name, executed_at) VALUES (?, ?, ?)",
                arrayOf<Any>(version, scriptName, System.currentTimeMillis())
            )
            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            FileLogger.e("MigrationLoader", "Migration failed: $scriptName", t)
            throw t
        } finally {
            db.endTransaction()
        }
        FileLogger.i("MigrationLoader", "Applied migration: $scriptName")
    }
}

object MigrationLoader {
    fun loadMigrations(context: Context): Array<Migration> {
        val assetManager = context.assets
        val migrationsDir = "migrations"
        val files = runCatching { assetManager.list(migrationsDir) }.getOrNull() ?: emptyArray()
        
        val migrations = mutableListOf<Migration>()
        
        // File format: {version}_{description}.sql, e.g., "7_add_workspace_path.sql"
        for (fileName in files) {
            if (!fileName.endsWith(".sql")) continue
            
            val versionStr = fileName.substringBefore('_')
            val version = versionStr.toIntOrNull() ?: continue
            
            val sqlContent = runCatching {
                assetManager.open("$migrationsDir/$fileName").bufferedReader().use { it.readText() }
            }.getOrNull() ?: continue
            
            val statements = SqlScriptSplitter.split(sqlContent)
            
            migrations.add(FileMigration(version, fileName, statements))
        }

        // 62 起改用幂等 Kotlin 版执行（SQL 文件保留作审计与编号校验）：兼容曾装过
        // 68（会话回收站）同属这一轨：ALTER ADD COLUMN 要按列存在性幂等补，见 Migration67To68。
        // 旧编号 60/61（annotations/session_team）中间开发版的设备——那类设备缺官方
        // 60/61 两列，需要在 62/63 里按列存在性补齐；正常设备行为等价。见 IdempotentMigrations.kt。
        migrations.removeAll { it is FileMigration && (it.version == 62 || it.version == 63 || it.version == 64 || it.version == 65 || it.version == 67 || it.version == 68 || it.version == 69 || it.version == 70 || it.version == 71 || it.version == 72 || it.version == 73 || it.version == 74 || it.version == 75 || it.version == 76 || it.version == 77 || it.version == 78 || it.version == 79 || it.version == 80 || it.version == 81) }
        migrations.addAll(idempotentMigrations)

        return migrations.toTypedArray()
    }

    /**
     * 幂等 Kotlin 迁移链（61→SCHEMA_VERSION）：不依赖 assets，纯 JVM 可直接实例化校验。
     * 历史教训：SQL 文件层连续性由 scripts/check_migrations.py 兑底，但该脚本看不到
     * Kotlin 链——65→66 曾在此断档（版本 66 被跳过）导致停在 65 的设备升级必崩。
     */
    val idempotentMigrations: List<Migration> = listOf(
        Migration61To62(),
        Migration62To63(),
        Migration63To64(),
        Migration64To65(),
        Migration66To67(),
        Migration67To68(),
        Migration68To69(),
        Migration69To70(),
        Migration70To71(),
        Migration71To72(),
        Migration72To73(),
        Migration73To74(),
        Migration74To75(),
        Migration75To76(),
        Migration76To77(),
        Migration77To78(),
        Migration78To79(),
        Migration79To80(),
        Migration80To81(),
    )
}
