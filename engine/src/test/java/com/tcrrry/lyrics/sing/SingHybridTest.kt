package com.tcrrry.lyrics.sing

import org.junit.Assert.*
import org.junit.Test
import org.francasio.sing.audio.backend.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.LongSupplier
import java.lang.reflect.Proxy

class SingHybridTest {
    private class Fake:InferenceBackend {
        val calls = AtomicInteger()
        var fail = false
        override val providerName = "test"
        override val shortProviderName = "test"
        override val modelSpec = SingModelSpec("test","test","test","fp32",6144,2048,1f,false,false,false,false,true,0,44100)
        override fun run(stftInput:FloatArray,vocalOutput:FloatArray) {
            calls.incrementAndGet()
            if (fail) error("failure")
            for (i in 0 until minOf(stftInput.size,vocalOutput.size)) vocalOutput[i] = stftInput[i]*.5f + .1f
        }
        override fun close() {}
    }
    private fun bridge() = Proxy.newProxyInstance(javaClass.classLoader,arrayOf(SingDspBridge::class.java)) { _,method,_ ->
        if (method.returnType == Int::class.javaPrimitiveType) 0 else null
    } as SingDspBridge

    @Test fun polarityCancelsBiasAndRestoresInput() {
        val backend=Fake()
        val data=floatArrayOf(.5f,.3f,-.7f,0f)
        val ref=data.clone()
        val out=FloatArray(4)
        val hybrid=SingHybrid()
        backend.run(data,out)
        assertTrue(hybrid.secondPass(backend,data,out,4){false})
        assertArrayEquals(ref,data,0f)
        assertArrayEquals(floatArrayOf(.25f,.15f,-.35f,0f),out,.000001f)
        assertFalse(hybrid.secondPass(backend,data,out,4){true})
        backend.fail=true
        assertTrue(runCatching { hybrid.secondPass(backend,data,out,4){false} }.isFailure)
        assertArrayEquals(ref,data,0f)
        assertTrue(SingHybrid.withinBudget(200,2460))
        assertFalse(SingHybrid.withinBudget(1000,2460))
    }
    @Test fun gentleKeepsCleanVoiceAndStereoRatio() {
        val v=floatArrayOf(.1f,.2f,-.1f,.4f)
        val clean=v.clone()
        SingHybrid.gentle(clean,v,1,1f)
        assertArrayEquals(clean,v,0f)
        SingHybrid.gentle(FloatArray(4){10f},v,1,1f)
        val factor=v[0]/clean[0]
        assertTrue(factor in .73f.. .99f)
        for(i in v.indices) assertEquals(factor,v[i]/clean[i],.00001f)
    }
    @Test fun stopDuringPrimingDrainsBeforeAcceptingNextBuffer() {
        val proc=SingAudioProcessor()
        proc.attachBackendForTest(Fake(),bridge())
        try {
            proc.isEnabled=true
            var out=ByteBuffer.allocate(0)
            val alloc=SingAudioProcessor.OutputBufferAllocator { n -> ByteBuffer.allocate(n).also { out=it } }
            fun input(n:Int,v:Float):ByteBuffer = ByteBuffer.allocate(n*8).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(n*2) { putFloat(v) }; flip()
            }
            proc.processDirect(input(5000,.25f),44100,2,4,alloc)
            proc.stopAfterDrain()
            val next=input(20,.5f)
            var frames=0
            repeat(10) {
                if(next.hasRemaining()) {
                    proc.processDirect(next,44100,2,4,alloc)
                    out.order(ByteOrder.LITTLE_ENDIAN)
                    while(out.remaining()>=8) {
                        val expected=if(frames<5000) .25f else .5f
                        assertEquals(expected,out.float,.00001f)
                        assertEquals(expected,out.float,.00001f)
                        frames++
                    }
                }
            }
            assertEquals(5020,frames)
            assertFalse(proc.isEnabled)
        } finally {proc.release()}
    }
    @Test fun hybridWorkerRunsTwiceAndCancelsOnExit() {
        val fake=Fake()
        val engine=SingSeparationEngine(fake,bridge(),LongSupplier { System.currentTimeMillis() })
        try {
            engine.qualityMode=SingConfig.QualityMode.HYBRID
            engine.activate()
            engine.pushInput(FloatArray(SingSeparationEngine.CHUNK_SAMPLES*2),SingSeparationEngine.CHUNK_SAMPLES)
            val until=System.nanoTime()+5_000_000_000L
            while (engine.availableVocalFrames==0L && System.nanoTime()<until) Thread.sleep(5)
            assertEquals(2,fake.calls.get())
            assertEquals(SingConfig.QualityMode.HYBRID,engine.effectiveQualityMode)
            assertTrue(engine.availableVocalFrames>0)
            val buffered = engine.availableVocalFrames
            engine.qualityMode = SingConfig.QualityMode.STANDARD
            assertTrue(engine.qualityStatus.contains("待切换"))
            assertEquals(buffered,engine.availableVocalFrames)
            engine.startExit()
            engine.reset()
            assertEquals(0L,engine.availableVocalFrames)
            assertEquals(SingConfig.QualityMode.STANDARD,engine.effectiveQualityMode)
        } finally {engine.release()}
    }
}

