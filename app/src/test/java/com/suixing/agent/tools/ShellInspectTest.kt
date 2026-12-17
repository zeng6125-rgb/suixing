package com.suixing.agent.tools

import com.suixing.agent.service.shellToolDrivesUi
import com.suixing.agent.service.shellToolDrivesUiKotlin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ShellInspectTest {
    private val driveUiSamples = listOf(
        "input tap 10 20",
        "input -d 0 tap 10 20",
        "input -d 4 tap 10 20",
        "input -d 00 tap 10 20",
        "input -d -0 tap 10 20",
        "input -d 0 draganddrop 10 20 30 40 800",
        "input -d 4 longpress 10 20",
        "input roll 1 2",
        "input drag 1 2 3 4",
        "input dragster 1 2",
        "am start -n example/.Main",
        "am start --display 4 -n example/.Main",
        "am start --display 0 -n example/.Main",
        "am start --display 4 input tap 10 20",
        "am start --display 4 -n example/.Main; input tap 10 20",
        "am startservice -n example/.Svc",
        "am start-activity --display 4 -n example/.A",
        "monkey -p com.example 1",
        "monkey --display-id 4 -p com.example 1",
        "monkey --display-id 0 1",
        "monkey -p com.example --display-id 0px --display-id 4 1",
        "ls -la",
        "cat report.txt",
        "fooinput tap 10 20",
    )

    private val inputFxSamples = listOf(
        "",
        "ls -la",
        "input tap 10 20",
        "input -d 0 --user 0 tap 12 34",
        "input -a -b tap 99 88",
        "input longpress 11 22 33 44 500",
        "input draganddrop 15 25 35 45",
        "input swipe 10 20 10 20 800",
        "input swipe 10 20 30 40 200",
        "input swipe 10 20 30 40; input swipe 5 6 5 6 800",
        "input text hello",
        "input keyevent 4",
        "input keyevent 3",
        "input keyevent 187",
        "input keyevent KEYCODE_HOME",
        "input keyevent KEYCODE_HOMESCREEN",
        "input keyevent KEYCODE_APP_SWITCH",
        "am start -n com.example/.Main",
        "am start-activity -n com.example/.Main",
        "am startservice -n com.example/.Svc",
        "monkey -p com.example 1",
        "input keyevent 3; input text hello",
        "input tap ${"9".repeat(60)} 20",
    )

    private val settingWriteSamples = listOf(
        "",
        "settings get global adb_enabled",
        "settings delete system screen_brightness",
        "settings put vendor foo 1",
        "settings put system screen_brightness 128",
        "settings put global k \"1\"",
        "settings put global k 'hello world'",
        "  settings\tput\tsecure\tenabled_services  a.b/c ",
        "settings put system a b\n",
        "settings put secure a b\r\n",
        "settings put global k ",
        "settings put global k  ",
        "settings put global k 1\n2",
        "settings put global k 1\n\n",
        "settings put global 中文_key '值 123'",
    )

    @Test fun kotlinFallbackMatchesExpectedRules() {
        assertTrue(inspectInputFxKotlin("input -d 0 tap 12 34").hasTap)
        assertTrue(inspectInputFxKotlin("input swipe 10 20 10 20 800").hasSwipeHold)
        assertFalse(inspectInputFxKotlin("input swipe 10 20 10 20 800").hasSwipe)
        assertFalse(inspectInputFxKotlin("input swipe 10 20 30 40; input swipe 5 6 5 6 800").hasSwipe)
        assertTrue(inspectInputFxKotlin("input keyevent KEYCODE_HOME").hasHandoff)
        assertFalse(inspectInputFxKotlin("input keyevent KEYCODE_HOME").hasTextOrKey)
        assertTrue(inspectInputFxKotlin("input keyevent KEYCODE_HOMESCREEN").hasTextOrKey)
        assertNull(parseSettingWriteKotlin("settings put global k 1\n2"))
        assertNull(parseSettingWriteKotlin("settings put global k "))
        assertEquals(SettingWrite("global", "k", ""), parseSettingWriteKotlin("settings put global k  "))
        assertFalse(shellToolDrivesUiKotlin("am start --display 4 input tap 10 20"))
    }

    @Test fun nativeShellInspectMatchesKotlinFallback() {
        assumeTrue(NativeShellInspect.available)
        for (cmd in driveUiSamples) {
            assertEquals(cmd, shellToolDrivesUiKotlin(cmd), shellToolDrivesUi("bash", cmd))
        }
        for (cmd in inputFxSamples) {
            assertEquals(cmd, inspectInputFxKotlin(cmd), inspectInputFx(cmd))
        }
        for (cmd in settingWriteSamples) {
            assertEquals(cmd, parseSettingWriteKotlin(cmd), parseSettingWrite(cmd))
        }
    }

    @Test fun isValidPackageNameAcceptsValidAndroidPackagesAndRejectsInjection() {
        assertTrue(isValidPackageName("com.suixing.agent"))
        assertTrue(isValidPackageName("com.example_1.app2"))
        assertFalse(isValidPackageName(""))
        assertFalse(isValidPackageName("com.example;rm -rf /"))
        assertFalse(isValidPackageName("com.example/app"))
        assertFalse(isValidPackageName("com.example\$(id)"))
    }

    @Test fun readOnlyShellClassifierAcceleratesSafeReadsAndNeverSkipsMutations() {
        val readOnly = listOf(
            "ls -la /sdcard/Download",
            "cat report.txt | grep -n 'foo > bar' | head -n 20",
            "pwd && id && uname -a",
            "pm list packages -3",
            "settings get system screen_brightness",
            "dumpsys activity top | head -n 40",
            "find . -maxdepth 3 -name '*.kt'",
            "git -C /data/local/tmp/repo status --short",
            "\"\$BB\" grep -rn hello .",
            "input tap 540 1200",
        )
        for (cmd in readOnly) {
            assertTrue("expected read-only: $cmd", isLikelyReadOnlyShellCommand(cmd))
        }
        val mutatingOrUnknown = listOf(
            "",
            "echo hello > out.txt",
            "cat a.txt >> b.txt",
            "rm -rf /tmp/x",
            "mv a.txt b.txt",
            "cp a.txt b.txt",
            "mkdir -p work/out",
            "touch a.txt",
            "find . -name '*.tmp' -delete",
            "find . -exec rm {} +",
            "sed -i 's/a/b/g' file.txt",
            "ls -la; touch x",
            "echo \$(touch x)",
            "echo `touch x`",
            "pm clear com.example.app",
            "settings put system screen_brightness 100",
            "git commit -m test",
            "python3 gen.py",
            "curl -o out.bin https://example.com",
        )
        for (cmd in mutatingOrUnknown) {
            assertFalse("expected observed/mutating: $cmd", isLikelyReadOnlyShellCommand(cmd))
        }
    }

    @Test fun shellNeedsBashDetectsBashExtensionsAndBusyBoxWhileKeepingPosixFast() {
        for (posix in listOf("ls -la", "cat a.txt | head -n 10", "pm list packages -3", "dumpsys activity", "git status", "input tap 100 200")) {
            assertFalse("expected POSIX sh fast path: $posix", shellNeedsBashKotlin(posix))
        }
        for (bashOnly in listOf("[[ -f a ]] && echo ok", "\"\$BB\" grep -rn foo .", "echo \${HOME}", "diff <(ls a) <(ls b)", "local x=1", "echo {1..5}", "((i++))")) {
            assertTrue("expected GNU Bash: $bashOnly", shellNeedsBashKotlin(bashOnly))
        }
        val pre = preInspectShellCommand("input tap 120 340")
        assertTrue(pre.drivesUi)
        assertTrue(pre.readOnly)
        assertFalse(pre.needsBash)
        assertFalse(pre.isSettingPut)
        assertTrue(pre.fx.hasTap)
        assertEquals(120f, pre.fx.tapX)
        assertEquals(340f, pre.fx.tapY)

        val settingPre = preInspectShellCommand("settings put global adb_enabled 1")
        assertTrue(settingPre.isSettingPut)
        assertFalse(settingPre.readOnly)
    }

    @Test fun shellResultRenderFormatsAndTruncatesWithoutDrift() {
        assertEquals("(无输出)", com.suixing.agent.capability.ShellResult(true, "  \n ", "", 0).render())
        assertEquals("命令失败，退出码 2", com.suixing.agent.capability.ShellResult(false, "", "  ", 2).render())
        assertEquals(
            "hello\n[stderr] warn",
            com.suixing.agent.capability.ShellResult(true, "  hello  ", " warn\n", 0).render(),
        )
        assertEquals(
            "[stderr] only err",
            com.suixing.agent.capability.ShellResult(false, "", " only err ", 1).render(),
        )
        val cut = com.suixing.agent.capability.ShellResult(true, "abcdefghij", "", 0).render(limit = 5)
        assertEquals("abcde\n…（输出过长已截断：仅显示前 5 字，本条输出共 10 字符）", cut)
    }

    @Test fun channelAndVerificationStayOutsideTheOutputLimit() {
        val result = com.suixing.agent.capability.ShellResult(true, "  hello ", " warn ", 0)
        for (limit in 0..22) {
            assertEquals("header\n" + result.render(limit) + "\nchecked",
                result.render(limit, prefix = "header\n", suffix = "\nchecked"))
        }
        val empty = com.suixing.agent.capability.ShellResult(true, "", "", 0)
        assertEquals("header\n(无输出)\nchecked", empty.render(prefix = "header\n", suffix = "\nchecked"))
    }
}
