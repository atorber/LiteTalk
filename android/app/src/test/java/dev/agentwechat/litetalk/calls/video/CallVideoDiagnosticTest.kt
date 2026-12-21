package dev.agentwechat.litetalk.calls.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallVideoDiagnosticTest {
    @Test fun reportHasStableIosCompatibleLines() {
        val diagnostic = CallVideoDiagnostic(
            camera = CallCameraStatus.ON,
            uplink = CallVideoDiagnostic.Uplink(CallVideoCodec.HEVC, 12, 10, 1, 30L),
            downlinkSubmitted = 5,
            downlinkRejected = 1,
            downlinkPresent = true,
        )
        val report = diagnostic.report("124")
        assertEquals(
            listOf(
                "XiaoeMei call video diagnostic v1",
                "build=124",
                "camera=on",
                "uplink.codec=hevc captured=12 encoded=10 queued=1 udp_packets=30",
                "downlink.stream=direct renderer_submitted=5 renderer_rejected=1",
            ),
            report.split("\n"),
        )
    }

    @Test fun reportOmitsUplinkAndMarksMissingDownlink() {
        val report = CallVideoDiagnostic(camera = CallCameraStatus.UNAVAILABLE).report("")
        assertTrue(report.contains("build=unknown"))
        assertTrue(report.contains("camera=unavailable"))
        assertTrue(report.contains("uplink=unavailable"))
        assertTrue(report.contains("downlink.stream=direct status=unavailable"))
        val group = CallVideoDiagnostic(selectedGroupStream = true).report("1.2.3")
        assertTrue(group.contains("downlink.stream=selected_group status=unavailable"))
    }

    @Test fun buildIsSanitizedAgainstInvalidCharacters() {
        assertTrue(CallVideoDiagnostic().report("1.2.3").contains("build=1.2.3"))
        assertTrue(CallVideoDiagnostic().report("1.2.3-ab").contains("build=unknown"))
        assertTrue(CallVideoDiagnostic().report("1234567890123456789012345").contains("build=unknown"))
        assertTrue(CallVideoDiagnostic().report("123456789012345678901234").contains("build=123456789012345678901234"))
    }

    @Test fun cameraStatusWireValuesMatchRust() {
        assertEquals(0, CallCameraStatus.UNAVAILABLE.wire)
        assertEquals(1, CallCameraStatus.OFF.wire)
        assertEquals(2, CallCameraStatus.WAITING.wire)
        assertEquals(3, CallCameraStatus.ON.wire)
        assertEquals(4, CallCameraStatus.FAILED.wire)
        assertEquals(CallCameraStatus.FAILED, CallCameraStatus.of(4))
        assertEquals(CallCameraStatus.UNAVAILABLE, CallCameraStatus.of(99))
        assertTrue(CallCameraStatus.WAITING.wantsOn)
        assertEquals(false, CallCameraStatus.UNAVAILABLE.canToggle)
        assertEquals("摄像头开启", CallCameraStatus.ON.title)
    }

    @Test fun placeholderFollowsPauseAndEmptyStates() {
        assertEquals("已暂停接收对方视频", callVideoStagePlaceholder(conference = false, remotePaused = true, hasVideo = true))
        assertEquals("已暂停接收群视频", callVideoStagePlaceholder(conference = true, remotePaused = true, hasVideo = false))
        assertNull(callVideoStagePlaceholder(conference = false, remotePaused = false, hasVideo = true))
        assertEquals("等待对方视频…", callVideoStagePlaceholder(conference = false, remotePaused = false, hasVideo = false))
        assertEquals("暂无成员开启摄像头", callVideoStagePlaceholder(conference = true, remotePaused = false, hasVideo = false))
        assertEquals("部分视频不可用，仍可语音通话", callVideoStagePlaceholder(conference = true, remotePaused = false, hasVideo = false, unavailable = true))
    }
}
