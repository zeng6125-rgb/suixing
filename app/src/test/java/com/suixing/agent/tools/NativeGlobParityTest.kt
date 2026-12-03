package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeGlobParityTest {

    @Test
    fun `kotlin fallback and native glob wrapper guard edge cases when native core is unavailable`() {
        val root = File("/tmp/glob-parity-root")
        val normalizedBase = root.absolutePath.replace('\\', '/').trimEnd('/') + "/"
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeGlob.nameMatches("*.kt", "Main.kt"))
            assertNull(NativeGlob.pathMatches("src/*.kt", File(root, "src/a.kt").absolutePath, normalizedBase))
            assertNull(NativeGlob.dirPrefixMatches("src/*.kt", File(root, "src").absolutePath, normalizedBase))

            if (!realAvailable) {
                // Exercises the real UnsatisfiedLinkError catch blocks when native library is not loaded.
                every { NativeCore.available } returns true
                assertNull(NativeGlob.nameMatches("*.kt", "Main.kt"))
                assertNull(NativeGlob.pathMatches("src/*.kt", File(root, "src/a.kt").absolutePath, normalizedBase))
                assertNull(NativeGlob.dirPrefixMatches("src/*.kt", File(root, "src").absolutePath, normalizedBase))
            }

            assertEquals(true, Glob.nameMatches("*.kt", "Main.KT"))
            assertEquals(false, Glob.nameMatches("*{a,b}.txt", "fa.txt"))
            assertEquals(false, Glob.nameMatches("*\\.kt", "a.kt"))
            assertEquals(true, Glob.nameMatches("*\\.kt", "a\\.kt"))

            val pathMatcher = Glob.pathMatcher("/src/main/**/Test?.kt", root)
            assertEquals(true, pathMatcher(File(root, "src/main/x/TestA.KT")))
            assertEquals(false, pathMatcher(File(root, "src/main/Test12.kt")))

            val dirMatcher = Glob.directoryMatcher("/src//main/*.kt", root)
            assertEquals(true, dirMatcher(File(root, "SRC")))
            assertEquals(true, dirMatcher(File(root, "SRC/OTHER")))
            assertEquals(false, dirMatcher(File(root, "app")))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin glob name path and directory matchers agree across edge cases`() {
        assumeTrue("Native library is unavailable", NativeCore.available)

        val root = File("/tmp/glob-parity-root")

        val nameCases = listOf(
            Triple("*.kt", "Main.KT", true),
            Triple("*.kt", "Main.kts", false),
            Triple("foo?bar.txt", "Foo1Bar.TXT", true),
            Triple("foo?bar.txt", "foo/bar.txt", false),
            Triple("a.b+c(1)[2]$3", "A.B+C(1)[2]$3", true),
            Triple("a.b+c(1)[2]$3", "axb+c(1)[2]$3", false),
            Triple("*{a,b}.txt", "fa.txt", false),
            Triple("*\\.kt", "a.kt", false),
            Triple("*\\.kt", "a\\.kt", true),
            Triple("中文?.txt", "中文A.txt", true),
            Triple("*ß*", "ß", true),
        )

        val pathCases = listOf(
            "**/src/*.kt" to listOf("src/a.kt", "x/src/A.KT", "src/sub/a.kt", "src/sub\\nested.kt"),
            "src/**/*.kt" to listOf("src/a.kt", "src/a/b/C.kt", "other/src/a.kt"),
            "/src/main/**/Test?.kt" to listOf("src/main/Test1.kt", "src/main/x/TestA.KT", "src/main/Test12.kt"),
            "**/*foo*bar*" to listOf("foobar", "dir/xFooYBarZ", "dir/foo/bar"),
            "a.b/**/c[0].md" to listOf("a.b/c[0].md", "a.b/x/y/C[0].MD", "axb/c[0].md"),
            "中文/**/*.md" to listOf("中文/a.md", "中文/sub/B.MD"),
        )

        val dirPatterns = listOf(
            "src/main/**/*.kt",
            "/src//main/*.kt",
            "src/*/java/*.kt",
            "*.kt",
            null,
        )
        val dirPaths = listOf(
            File(root, "src"),
            File(root, "src/main"),
            File(root, "SRC/OTHER"),
            File(root, "app"),
        )

        val nativeNames = nameCases.map { (p, n, _) -> Glob.nameMatches(p, n) }
        val nativePaths = pathCases.map { (p, rels) ->
            val matcher = Glob.pathMatcher(p, root)
            rels.map { rel -> matcher(File(root, rel)) }
        }
        val nativeDirs = dirPatterns.map { p ->
            val matcher = Glob.directoryMatcher(p, root)
            dirPaths.map { dir -> matcher(dir) }
        }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            nameCases.forEachIndexed { idx, (pattern, name, expected) ->
                val fallback = Glob.nameMatches(pattern, name)
                assertEquals("nameMatches($pattern, $name) vs expected", expected, fallback)
                assertEquals("nameMatches($pattern, $name)", fallback, nativeNames[idx])
            }
            pathCases.forEachIndexed { pidx, (pattern, rels) ->
                val matcher = Glob.pathMatcher(pattern, root)
                rels.forEachIndexed { ridx, rel ->
                    assertEquals(
                        "pathMatcher($pattern, $rel)",
                        matcher(File(root, rel)),
                        nativePaths[pidx][ridx],
                    )
                }
            }
            dirPatterns.forEachIndexed { pidx, pattern ->
                val matcher = Glob.directoryMatcher(pattern, root)
                dirPaths.forEachIndexed { didx, dir ->
                    assertEquals(
                        "directoryMatcher($pattern, ${dir.path})",
                        matcher(dir),
                        nativeDirs[pidx][didx],
                    )
                }
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
