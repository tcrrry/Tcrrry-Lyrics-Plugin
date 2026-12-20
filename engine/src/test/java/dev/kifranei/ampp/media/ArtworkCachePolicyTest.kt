package dev.kifranei.ampp.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkCachePolicyTest {
    @Test
    fun `targetRasterSize preserves large tablet dimensions up to maxDim`() {
        assertEquals(1200 to 1200, ArtworkCachePolicy.targetRasterSize(1200, 1200, 600, 600))
        assertEquals(1080 to 1080, ArtworkCachePolicy.targetRasterSize(640, 640, 1080, 1080))
        assertEquals(1400 to 1400, ArtworkCachePolicy.targetRasterSize(1800, 1800, 3000, 3000))
    }

    @Test
    fun `targetRasterSize keeps aspect ratio when capping large images`() {
        assertEquals(1400 to 700, ArtworkCachePolicy.targetRasterSize(2000, 1000, 2800, 1400))
    }

    @Test
    fun `shouldCacheBitmap rejects tiny thumbnails and unlaid-out views`() {
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(0, 0, 1000, 1000, 0, 0))
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(96, 96, 600, 600, 0, 0))
    }

    @Test
    fun `shouldCacheBitmap rejects low-res drawable bound into large tablet view`() {
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(1000, 1000, 140, 140, 0, 0))
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(1000, 1000, 500, 500, 0, 0))
        assertTrue(ArtworkCachePolicy.shouldCacheBitmap(1000, 1000, 900, 900, 0, 0))
    }

    @Test
    fun `shouldCacheBitmap never downgrades cached cover and allows upgrades`() {
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(600, 600, 600, 600, 1200, 1200))
        assertFalse(ArtworkCachePolicy.shouldCacheBitmap(1000, 1000, 1000, 1000, 1000, 1000))
        assertTrue(ArtworkCachePolicy.shouldCacheBitmap(1200, 1200, 1200, 1200, 600, 600))
    }

    @Test
    fun `canUseCachedFallback rejects shrunk bitmap on large tablet view`() {
        assertFalse(ArtworkCachePolicy.canUseCachedFallback(100, 100, 100, 100))
        assertFalse(ArtworkCachePolicy.canUseCachedFallback(512, 512, 1000, 1000))
        assertFalse(ArtworkCachePolicy.canUseCachedFallback(640, 640, 1200, 1200))
        assertTrue(ArtworkCachePolicy.canUseCachedFallback(900, 900, 1000, 1000))
        assertTrue(ArtworkCachePolicy.canUseCachedFallback(1200, 1200, 1000, 1000))
        assertTrue(ArtworkCachePolicy.canUseCachedFallback(600, 600, 0, 0))
    }
}
