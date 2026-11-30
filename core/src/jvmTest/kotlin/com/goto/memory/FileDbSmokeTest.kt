package com.goto.memory

import com.goto.memory.store.DriverFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/** 文件库冒烟：复现 server 启动时 "database connection closed"。 */
class FileDbSmokeTest {

    @Test
    fun `file-backed db create works`() {
        val dir = Files.createTempDirectory("goto-filedb-test")
        val path = dir.resolve("t.db").toString().replace('\\', '/')
        val handles = DriverFactory().create(
            DriverFactory.Config(dbPath = "jdbc:sqlite:$path"),
        )
        // 连接可用性：再执行一次 PRAGMA
        handles.connection.createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs ->
                rs.next()
                assertTrue(rs.getLong(1) >= 1, "user_version should be set (got ${rs.getLong(1)})")
            }
        }
    }
}
