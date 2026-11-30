package com.aicode.core.db

import com.aicode.feature.agent.data.local.database.AgentDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 迁移梯子连续性（纯 JVM，工作目录 = 模块根 app/）：加载集 = SQL 资产（排除列表外）∪
 * Kotlin 幂等链，Room 升级是逐版图搜索——任何一版缺 (N-1→N) 边，停在该版的设备升级即崩。
 * scripts/check_migrations.py 只看 SQL 文件清单、MigrationLoaderExclusionTest 只看排除契约，
 * 均看不见「加载集全梯子」——本测试补上这两层盲区（曾误判 65→66 断档即源于此）。
 */
class MigrationChainContinuityTest {

    @Test
    fun loaded_migration_ladder_is_continuous_up_to_schema_version() {
        val source = File("src/main/java/com/aicode/core/db/MigrationLoader.kt").readText()

        val sqlFiles = File("src/main/assets/migrations")
            .listFiles { f -> f.name.endsWith(".sql") }
            .orEmpty()
            .map { it.name.substringBefore('_').toInt() }
            .toSet()
        val excluded = Regex("""it\.version == (\d+)""").findAll(source)
            .map { it.groupValues[1].toInt() }
            .toSet()
        val sqlEdges = (sqlFiles - excluded).map { it - 1 to it }.toSet()

        val kotlinEdges = Regex("""Migration(\d+)To(\d+)\(\)""").findAll(source)
            .map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            .toSet()

        val edges = sqlEdges + kotlinEdges
        assertTrue("解析不到任何迁移边", edges.isNotEmpty())

        // 最低 SQL 资产为 8_xxx.sql（边 7→8）；更早为初版开发期版本，未随包发布。
        val lowest = edges.minOf { it.first }
        var v = lowest
        while (v < AgentDatabase.SCHEMA_VERSION) {
            val edge = edges.firstOrNull { it.first == v }
                ?: error("迁移梯子在 $v 处断档（缺 ${v}→${v + 1} 边，停在该版的设备升级必崩）")
            assertEquals("一条边只能前进 1 版：$edge", v + 1, edge.second)
            v = edge.second
        }
        assertEquals(AgentDatabase.SCHEMA_VERSION, v)
    }
}
