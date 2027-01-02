package com.bydmate.app.ui.settings

import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.diagnostics.AudioMonitorSink
import com.bydmate.app.media.ChannelVolume
import com.bydmate.app.media.ChannelVolumes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelVolumesViewModelTest {

    /** The car's streams in memory. A stream in [refusing] ignores writes; [landsOn] changes them. */
    private class FakeChannelVolumes : ChannelVolumes {
        val streams = mutableMapOf<Int, ChannelVolume>()
        val writes = mutableListOf<Pair<Int, Int>>()
        val refusing = mutableSetOf<Int>()
        val landsOn = mutableMapOf<Int, Int>()
        var reads = 0

        fun put(stream: Int, level: Int, min: Int = 0, max: Int = 10, isMuted: Boolean = false) {
            streams[stream] = ChannelVolume(stream, level, min, max, isMuted)
        }

        override fun read(stream: Int): ChannelVolume? {
            reads++
            return streams[stream]
        }

        override fun write(stream: Int, level: Int) {
            writes += stream to level
            if (stream in refusing) return
            streams[stream] = streams.getValue(stream).copy(level = landsOn[stream] ?: level)
        }
    }

    /** Runs the newest block first, as a thread pool may: only the ViewModel can keep the order. */
    private class NewestFirstDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runNext(): Boolean = queue.removeLastOrNull()?.also { it.run() } != null
    }

    private val volumes = FakeChannelVolumes()
    private val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        AudioMonitor.install(null)
        Dispatchers.resetMain()
    }

    private fun viewModel() = ChannelVolumesViewModel(volumes, dispatcher)

    private fun TestScope.watching(viewModel: ChannelVolumesViewModel): Job {
        val job = launch { viewModel.watch() }
        runCurrent()
        return job
    }

    private fun ChannelVolumesViewModel.entry(stream: Int) = entries.value.single { it.channel.stream == stream }

    @Test
    fun `watch lists the streams the car has, follows outside changes and never writes`() = runTest(dispatcher) {
        volumes.put(3, level = 4)
        volumes.put(17, level = 0, min = 5, max = 24, isMuted = true)
        val viewModel = viewModel()
        val job = watching(viewModel)

        assertEquals(listOf(3, 17), viewModel.entries.value.map { it.channel.stream })
        volumes.put(3, level = 9)
        advanceTimeBy(1_001)
        runCurrent()

        assertEquals(9, viewModel.entry(3).channel.level)
        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)
        job.cancel()
    }

    @Test
    fun `cancelling watch stops all reading`() = runTest(dispatcher) {
        volumes.put(3, level = 4)
        val job = watching(viewModel())
        job.cancel()
        runCurrent()
        val readsAtCancel = volumes.reads

        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(readsAtCancel, volumes.reads)
    }

    @Test
    fun `quick presses apply in order, each from a fresh reading and held at the maximum`() = runTest(dispatcher) {
        volumes.put(3, level = 9, max = 10)
        val io = NewestFirstDispatcher()
        val viewModel = ChannelVolumesViewModel(volumes, io)

        viewModel.step(3, 1)
        viewModel.step(3, 1)
        viewModel.step(3, -1)
        do {
            runCurrent()
        } while (io.runNext())

        assertEquals(listOf(3 to 10, 3 to 9), volumes.writes)
    }

    @Test
    fun `a press starts from the level the car has now, not the one shown`() = runTest(dispatcher) {
        volumes.put(3, level = 4)
        val viewModel = viewModel()
        val job = watching(viewModel)
        job.cancel()
        volumes.put(3, level = 8)

        viewModel.step(3, 1)
        runCurrent()

        assertEquals(listOf(3 to 9), volumes.writes)
        assertEquals(9, viewModel.entry(3).channel.level)
    }

    @Test
    fun `minus at the minimum writes nothing and reports nothing`() = runTest(dispatcher) {
        volumes.put(17, level = 5, min = 5, max = 24)
        val viewModel = viewModel()
        val job = watching(viewModel)

        viewModel.step(17, -1)
        runCurrent()

        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)
        assertEquals(null, viewModel.entry(17).notTaken)
        job.cancel()
    }

    @Test
    fun `a muted channel below its minimum is not raised by minus but plus goes to the minimum`() =
        runTest(dispatcher) {
            volumes.put(17, level = 0, min = 5, max = 24, isMuted = true)
            val viewModel = viewModel()

            viewModel.step(17, -1)
            runCurrent()
            assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)

            viewModel.step(17, 1)
            runCurrent()
            assertEquals(listOf(17 to 5), volumes.writes)
        }

    @Test
    fun `the mute stream is never written`() = runTest(dispatcher) {
        volumes.put(16, level = 4)
        val viewModel = viewModel()

        viewModel.step(16, 1)
        viewModel.step(16, -1)
        runCurrent()

        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)
    }

    @Test
    fun `a refused level is reported on that entry only until the channel changes`() = runTest(dispatcher) {
        volumes.put(3, level = 4)
        volumes.put(12, level = 6)
        volumes.refusing += 12
        val viewModel = viewModel()
        val job = watching(viewModel)

        viewModel.step(12, 1)
        viewModel.step(3, 1)
        runCurrent()
        advanceTimeBy(2_001)
        runCurrent()

        assertEquals(7, viewModel.entry(12).notTaken)
        assertEquals(6, viewModel.entry(12).channel.level)
        assertEquals(null, viewModel.entry(3).notTaken)
        assertEquals(5, viewModel.entry(3).channel.level)

        volumes.put(12, level = 2)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(null, viewModel.entry(12).notTaken)
        job.cancel()
    }

    @Test
    fun `a level the car changed differently is shown with what was asked, until a press that lands`() =
        runTest(dispatcher) {
            volumes.put(3, level = 4)
            volumes.landsOn[3] = 8
            val viewModel = viewModel()
            val job = watching(viewModel)

            viewModel.step(3, 1)
            runCurrent()
            assertEquals(5, viewModel.entry(3).notTaken)
            assertEquals(8, viewModel.entry(3).channel.level)

            volumes.landsOn.clear()
            viewModel.step(3, 1)
            runCurrent()
            assertEquals(null, viewModel.entry(3).notTaken)
            assertEquals(9, viewModel.entry(3).channel.level)
            job.cancel()
        }

    @Test
    fun `a stream that stops answering is dropped and not written while the others keep working`() =
        runTest(dispatcher) {
            volumes.put(3, level = 4)
            volumes.put(12, level = 6)
            val viewModel = viewModel()
            val job = watching(viewModel)
            volumes.streams.remove(12)

            viewModel.step(12, 1)
            viewModel.step(3, 1)
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()

            assertEquals(listOf(3 to 5), volumes.writes)
            assertEquals(listOf(3), viewModel.entries.value.map { it.channel.stream })
            job.cancel()
        }

    @Test
    fun `each press is reported to the audio monitor with stream, from, requested and result`() =
        runTest(dispatcher) {
            val events = mutableListOf<List<Pair<String, Any?>>>()
            AudioMonitor.install(object : AudioMonitorSink {
                override fun record(area: String, what: String, fields: List<Pair<String, Any?>>) {
                    events += fields
                }

                override fun requestSystemDump(reason: String) = Unit
            })
            volumes.put(12, level = 6)
            volumes.refusing += 12

            viewModel().step(12, 1)
            runCurrent()

            assertEquals(listOf(listOf("stream" to 12, "from" to 6, "requested" to 7, "result" to 6)), events)
        }
}
