package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.TestImageBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 烧录共享状态：事件折叠、取消语义、日志导出 */
class FlashControllerTest {
    @Test
    fun eventsAreFoldedIntoTheUiState() {
        FlashController.reset()
        FlashController.starting()
        assertTrue(FlashController.state.value.running)

        FlashController.onEvent(FlashEvent.Log(LogLevel.INFO, "hello"))
        FlashController.onEvent(FlashEvent.StagesDefined(Stage.FOR_FES))
        FlashController.onEvent(FlashEvent.StageStarted(Stage.FES_QUERY))
        val since = FlashController.state.value.currentSince
        assertTrue(since > 0)
        FlashController.onEvent(FlashEvent.StageCompleted(Stage.FES_QUERY))
        assertEquals(0L, FlashController.state.value.currentSince)
        FlashController.onEvent(FlashEvent.StageStarted(Stage.FES_PARTITIONS))
        FlashController.onEvent(FlashEvent.PartitionStarted("boot", 1, 3, 1000))
        FlashController.onEvent(FlashEvent.Progress(500, 1000, 42.5f, 2048))
        var state = FlashController.state.value
        assertEquals(listOf("hello"), state.log.map { it.message })
        assertEquals(Stage.FOR_FES, state.stages)
        assertEquals(listOf(Stage.FES_QUERY), state.completed)
        assertEquals(Stage.FES_PARTITIONS, state.current)
        assertEquals("boot", state.partitionName)
        assertEquals(500L, state.stageProgress)
        assertEquals(1000L, state.stageTotal)
        assertEquals(42.5f, state.overallPercent, 0f)
        assertEquals(2048L, state.bytesPerSecond)
        assertTrue(state.running)

        FlashController.onEvent(FlashEvent.Finished(PostAction.REBOOT, verificationFailures = 1))
        state = FlashController.state.value
        assertFalse(state.running)
        assertTrue(state.isDone)
        assertEquals(1, state.finished!!.verificationFailures)
        assertEquals(100f, state.overallPercent, 0f)
    }

    @Test
    fun failureAndReset() {
        FlashController.reset()
        FlashController.starting()
        FlashController.onEvent(FlashEvent.Failed(FlashError(FlashErrorKind.USB_TIMEOUT, "慢")))
        assertTrue(FlashController.state.value.isDone)
        assertEquals(FlashErrorKind.USB_TIMEOUT, FlashController.state.value.failed!!.error.kind)

        val exported = FlashController.exportText()
        assertTrue(exported.contains("FAILED (USB_TIMEOUT): 慢"))

        FlashController.reset()
        assertFalse(FlashController.state.value.running)
        assertFalse(FlashController.state.value.isDone)
        assertTrue(FlashController.state.value.log.isEmpty())
    }

    @Test
    fun logIsCapped() {
        FlashController.reset()
        repeat(FlashController.MAX_LOG_LINES + 50) { FlashController.onEvent(FlashEvent.Log(LogLevel.DEBUG, "line $it")) }
        val log = FlashController.state.value.log
        assertEquals(FlashController.MAX_LOG_LINES, log.size)
        assertEquals("line ${FlashController.MAX_LOG_LINES + 49}", log.last().message)
    }

    @Test
    fun cancellingWhileIdleIsIgnoredAndCancelsTheNextRunIfRequestedBeforeBegin() {
        FlashController.reset()
        // 空闲时取消什么都不做
        FlashController.cancel()

        FlashController.starting()
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = RecordingBackend()
            val session = FlashSession(packer, FlashRequest(FlashMode.FULL_ERASE, null, true, PostAction.NONE), backend, FlashController::onEvent)
            // 开始前就点了取消：会话一开始就停，设备不会被打开
            FlashController.cancel()
            FlashController.begin(session, Thread.currentThread())
            session.run()
            assertEquals(FlashErrorKind.CANCELLED, (FlashController.state.value.failed ?: error("no failure")).error.kind)
            assertEquals(0, backend.openCalls)
            FlashController.end()
        }
        // 没有进行中的烧录时，再次取消不会留下"待取消"标记
        FlashController.cancel()
        FlashController.reset()
        assertFalse(FlashController.state.value.running)
    }

    private class RecordingBackend : DeviceBackend {
        var openCalls = 0

        override fun scanDevices(): List<DeviceLocation> = emptyList()

        override fun openDevice(location: DeviceLocation): EfexSession {
            openCalls++
            error("no device")
        }
    }

    @Test
    fun cancelDuringPreparationIsReflectedByTheSession() {
        FlashController.reset()
        FlashController.starting()
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer: FirmwarePacker ->
            val backend = RecordingBackend()
            val session = FlashSession(packer, FlashRequest(FlashMode.FULL_ERASE, null, true, PostAction.NONE), backend, FlashController::onEvent)
            FlashController.begin(session, Thread.currentThread())
            FlashController.cancel()
            session.run()
            assertEquals(FlashErrorKind.CANCELLED, FlashController.state.value.failed!!.error.kind)
            FlashController.end()
            FlashController.reset()
        }
        // cancel() 会中断烧录线程（这里就是测试线程自己）：清掉中断标志
        Thread.interrupted()
    }
}
