package dev.steenbakker.mobile_scanner

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.media.Image
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalLensFacing
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.steenbakker.mobile_scanner.objects.DetectionSpeed
import io.flutter.view.TextureRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/*
 * This demonstrates a simple unit test of the Kotlin portion of this plugin's implementation.
 *
 * These run on Robolectric, which provides working implementations of the Android framework
 * classes that `isBarcodeInScanWindow` depends on. Against the stub `android.jar` that plain
 * JVM unit tests use, `Rect` and `Point` throw on every call.
 *
 * Once you have built the plugin's example app, you can run these tests from the command
 * line by running `./gradlew :mobile_scanner:testDebugUnitTest` in the `example/android/`
 * directory, or you can run them directly from IDEs that support JUnit such as Android Studio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class MobileScannerTest {

    private fun createMobileScanner(
        barcodeScanner: BarcodeScanner = Mockito.mock(BarcodeScanner::class.java),
        // Stopping the scanner casts the activity to a LifecycleOwner,
        // and starting it asks the activity for its main executor.
        activity: Activity = Mockito.mock(
            Activity::class.java,
            Mockito.withSettings().extraInterfaces(LifecycleOwner::class.java),
        ).also { Mockito.`when`(it.mainExecutor).thenReturn(Executor { task -> task.run() }) },
        textureRegistry: TextureRegistry = Mockito.mock(TextureRegistry::class.java),
        deviceOrientationListener: DeviceOrientationListener =
            Mockito.mock(DeviceOrientationListener::class.java),
        cameraProviderFactory: (Context) -> ListenableFuture<ProcessCameraProvider> = {
            throw AssertionError("The camera provider was not expected to be requested")
        },
        onDetect: MobileScannerCallback = { _, _, _, _ -> },
        onError: (String) -> Unit = {},
        inputImageFactory: (Image, Int) -> InputImage = { _, _ ->
            Mockito.mock(InputImage::class.java)
        },
    ): MobileScanner {
        return MobileScanner(
            activity,
            textureRegistry,
            onDetect,
            onError,
            deviceOrientationListener,
            { _: BarcodeScannerOptions? -> barcodeScanner },
            inputImageFactory,
            cameraProviderFactory,
        ).also { it.scanner = barcodeScanner }
    }

    @OptIn(ExperimentalLensFacing::class)
    private fun MobileScanner.startWithDefaults(
        onStarted: () -> Unit,
        onError: (Exception) -> Unit,
        reportEmptyFrames: Boolean = false,
    ) {
        start(
            barcodeScannerOptions = null,
            returnImage = false,
            cameraPosition = CameraSelector.DEFAULT_BACK_CAMERA,
            torch = false,
            autoTorchEnabled = false,
            detectionSpeed = DetectionSpeed.NORMAL,
            torchStateCallback = {},
            zoomScaleStateCallback = {},
            mobileScannerStartedCallback = { onStarted() },
            mobileScannerErrorCallback = onError,
            detectionTimeout = 250,
            cameraResolutionWanted = null,
            invertImage = false,
            initialZoom = null,
            reportEmptyFrames = reportEmptyFrames,
        )
    }

    private fun createBarcode(vararg cornerPoints: Point): Barcode {
        val barcode = Mockito.mock(Barcode::class.java)

        Mockito.`when`(barcode.cornerPoints).thenReturn(arrayOf(*cornerPoints))

        return barcode
    }

    private fun createImage(width: Int, height: Int): ImageProxy {
        val imageInfo = Mockito.mock(ImageInfo::class.java)

        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)

        val image = Mockito.mock(ImageProxy::class.java)

        Mockito.`when`(image.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(image.width).thenReturn(width)
        Mockito.`when`(image.height).thenReturn(height)

        return image
    }

    // A barcode occupying the middle of a 400x400 image.
    private fun createBarcodeInCenter(): Barcode = createBarcode(
        Point(150, 150),
        Point(250, 150),
        Point(250, 250),
        Point(150, 250),
    )

    private fun analyzeUntilFrameClosed(mobileScanner: MobileScanner, imageProxy: ImageProxy) {
        val closed = CountDownLatch(1)
        Mockito.doAnswer {
            closed.countDown()
            null
        }.`when`(imageProxy).close()

        mobileScanner.captureOutput.analyze(imageProxy)

        // The continuation runs on Dispatchers.Default; task listeners use the main looper.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (closed.count > 0 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            closed.await(10, TimeUnit.MILLISECONDS)
        }

        assertTrue("Barcode processing did not release its frame", closed.count == 0L)
        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    private fun assertInvertedFallbackReleasesFrame(fallbackTask: Task<List<Barcode>>, reportEmptyFrames: Boolean = false) {
        // The mocked scanner skips ML Kit initialization, which fromBitmap requires.
        MlKitContext.initializeIfNeeded(RuntimeEnvironment.getApplication())
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val errors = mutableListOf<String>()
        val detections = mutableListOf<List<Map<String, Any?>>>()
        @Suppress("UNCHECKED_CAST")
        val provider = Mockito.mock(ListenableFuture::class.java) as ListenableFuture<ProcessCameraProvider>
        val mobileScanner = createMobileScanner(
            barcodeScanner,
            cameraProviderFactory = { provider },
            onDetect = { barcodes, _, _, _ -> detections.add(barcodes) },
            onError = { errors.add(it) },
        ) { _, _ -> inputImage }
        mobileScanner.startWithDefaults(onStarted = {}, onError = { throw it }, reportEmptyFrames = reportEmptyFrames)
        val imageProxy = createImage(2, 2)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(imageProxy.toBitmap()).thenReturn(bitmap)
        Mockito.`when`(barcodeScanner.process(Mockito.any(InputImage::class.java)))
            .thenReturn(Tasks.forResult(emptyList()), fallbackTask)

        analyzeUntilFrameClosed(mobileScanner, imageProxy)

        val processedImages = ArgumentCaptor.forClass(InputImage::class.java)
        Mockito.verify(barcodeScanner, Mockito.times(2).description("Scanner errors: $errors")).process(processedImages.capture())
        Mockito.verify(imageProxy, Mockito.times(1)).toBitmap()
        assertTrue(bitmap.isRecycled)
        assertTrue(processedImages.allValues[1].bitmapInternal!!.isRecycled)
        if (fallbackTask.isSuccessful) {
            assertTrue("Unexpected scanner errors: $errors", errors.isEmpty())
            if (fallbackTask.result.isEmpty() && !reportEmptyFrames) {
                assertTrue(detections.isEmpty())
            } else {
                assertEquals(fallbackTask.result.size, detections.single().size)
            }
        } else {
            assertTrue(detections.isEmpty())
            assertEquals(if (fallbackTask.isCanceled) 0 else 1, errors.size)
        }
    }

    @Test
    fun isBarcodeInScanWindow_canHandleNaNValues() {
        // Intentional suppression for the mock value in the test,
        // since there is no NaN constant.
        @Suppress("DIVISION_BY_ZERO")
        val notANumber = 0.0f / 0.0f

        // A scan window that covers the entire image, and so would contain the barcode,
        // except that one of its dimensions is invalid. Rounding NaN fails, and we want
        // `false` rather than a false positive.
        val scanWindow: List<Float> = listOf(0f, notANumber, 1f, 1f)

        assertFalse(
            createMobileScanner().isBarcodeInScanWindow(
                scanWindow,
                createBarcodeInCenter(),
                createImage(400, 400),
            )
        )
    }

    @Test
    fun isBarcodeInScanWindow_barcodeInsideScanWindow_returnsTrue() {
        // A scan window that covers the entire image.
        val scanWindow: List<Float> = listOf(0f, 0f, 1f, 1f)

        assertTrue(
            createMobileScanner().isBarcodeInScanWindow(
                scanWindow,
                createBarcodeInCenter(),
                createImage(400, 400),
            )
        )
    }

    @Test
    fun isBarcodeInScanWindow_barcodeOutsideScanWindow_returnsFalse() {
        // A scan window that covers only the top left quarter of the image,
        // which the barcode in the center falls outside of.
        val scanWindow: List<Float> = listOf(0f, 0f, 0.25f, 0.25f)

        assertFalse(
            createMobileScanner().isBarcodeInScanWindow(
                scanWindow,
                createBarcodeInCenter(),
                createImage(400, 400),
            )
        )
    }

    @Test
    fun isBarcodeInScanWindow_barcodeWithoutCornerPoints_returnsFalse() {
        val scanWindow: List<Float> = listOf(0f, 0f, 1f, 1f)

        val barcode = Mockito.mock(Barcode::class.java)

        Mockito.`when`(barcode.cornerPoints).thenReturn(null)

        assertFalse(
            createMobileScanner().isBarcodeInScanWindow(
                scanWindow,
                barcode,
                createImage(400, 400),
            )
        )
    }

    @Test
    fun captureOutput_closesImageProxyWhenMediaImageIsNull() {
        val mobileScanner = createMobileScanner()
        val imageProxy = Mockito.mock(ImageProxy::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(null)

        mobileScanner.captureOutput.analyze(imageProxy)

        Mockito.verify(imageProxy).close()
    }

    @Test
    fun captureOutput_closesImageProxyWhenBarcodeProcessingFails() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val mobileScanner = createMobileScanner(barcodeScanner) { _, _ -> inputImage }
        val imageProxy = Mockito.mock(ImageProxy::class.java)
        val imageInfo = Mockito.mock(ImageInfo::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(imageProxy.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)
        Mockito.`when`(barcodeScanner.process(inputImage))
            .thenReturn(Tasks.forException(IllegalStateException("ML Kit failure")))

        analyzeUntilFrameClosed(mobileScanner, imageProxy)

        Mockito.verify(imageProxy, Mockito.never()).toBitmap()
    }

    @Test
    fun captureOutput_closesImageProxyWhenNoBarcodeIsDetected() {
        assertInvertedFallbackReleasesFrame(Tasks.forResult(emptyList()))
    }

    @Test
    fun captureOutput_reportsOneEmptyFrameOnlyAfterBothScansFindNothing() {
        assertInvertedFallbackReleasesFrame(Tasks.forResult(emptyList()), reportEmptyFrames = true)
        assertInvertedFallbackReleasesFrame(Tasks.forResult(listOf(createBarcodeInCenter())), reportEmptyFrames = true)
        assertInvertedFallbackReleasesFrame(Tasks.forException(IllegalStateException("ML Kit failure")), reportEmptyFrames = true)
        assertInvertedFallbackReleasesFrame(Tasks.forCanceled(), reportEmptyFrames = true)
    }

    @Test
    fun captureOutput_closesImageProxyWhenBarcodeProcessingIsCanceled() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val mobileScanner = createMobileScanner(barcodeScanner) { _, _ -> inputImage }
        val imageProxy = Mockito.mock(ImageProxy::class.java)
        val imageInfo = Mockito.mock(ImageInfo::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(imageProxy.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)
        Mockito.`when`(barcodeScanner.process(inputImage)).thenReturn(Tasks.forCanceled())

        analyzeUntilFrameClosed(mobileScanner, imageProxy)

        Mockito.verify(imageProxy, Mockito.never()).toBitmap()
    }

    @Test
    fun captureOutput_skipsBitmapConversionWhenOriginalFrameContainsBarcode() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val errors = mutableListOf<String>()
        val detections = mutableListOf<List<Map<String, Any?>>>()
        val mobileScanner = createMobileScanner(
            barcodeScanner,
            onDetect = { barcodes, _, _, _ -> detections.add(barcodes) },
            onError = { errors.add(it) },
        ) { _, _ -> inputImage }
        val imageProxy = createImage(2, 2)
        val barcode = createBarcodeInCenter()

        Mockito.`when`(barcode.rawValue).thenReturn("normal-code")
        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(barcodeScanner.process(inputImage))
            .thenReturn(Tasks.forResult(listOf(barcode)))

        analyzeUntilFrameClosed(mobileScanner, imageProxy)

        Mockito.verify(barcodeScanner, Mockito.times(1)).process(inputImage)
        Mockito.verify(imageProxy, Mockito.never()).toBitmap()
        assertTrue("Unexpected scanner errors: $errors", errors.isEmpty())
        assertEquals("normal-code", detections.single().single()["rawValue"])
    }

    @Test
    fun captureOutput_closesImageProxyWhenInvertedFrameContainsBarcode() {
        assertInvertedFallbackReleasesFrame(Tasks.forResult(listOf(createBarcodeInCenter())))
    }

    @Test
    fun captureOutput_closesImageProxyWhenInvertedProcessingFails() {
        assertInvertedFallbackReleasesFrame(Tasks.forException(IllegalStateException("Inverted ML Kit failure")))
    }

    @Test
    fun captureOutput_closesImageProxyWhenInvertedProcessingIsCanceled() {
        assertInvertedFallbackReleasesFrame(Tasks.forCanceled())
    }

    @Test
    fun captureOutput_closesImageProxyWhenProcessingThrowsSynchronously() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val mobileScanner = createMobileScanner(barcodeScanner) { _, _ -> inputImage }
        val imageProxy = Mockito.mock(ImageProxy::class.java)
        val imageInfo = Mockito.mock(ImageInfo::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(imageProxy.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)
        Mockito.`when`(barcodeScanner.process(inputImage))
            .thenThrow(IllegalStateException("Synchronous ML Kit failure"))

        mobileScanner.captureOutput.analyze(imageProxy)

        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun createSurfaceProvider_skipsRequestWhenSurfaceProducerWasReleased() {
        val mobileScanner = createMobileScanner()
        val surfaceProducer = Mockito.mock(TextureRegistry.SurfaceProducer::class.java)
        val request = Mockito.mock(SurfaceRequest::class.java)

        mobileScanner.surfaceProducer = surfaceProducer
        val surfaceProvider = mobileScanner.createSurfaceProvider(surfaceProducer)

        // Simulate `stop()` / `dispose()` releasing the camera before CameraX
        // delivers the pending surface request.
        mobileScanner.surfaceProducer = null

        surfaceProvider.onSurfaceRequested(request)

        Mockito.verify(request).willNotProvideSurface()
        Mockito.verifyNoInteractions(surfaceProducer)
    }

    @Test
    fun createSurfaceProvider_skipsRequestWhenSurfaceProducerWasReplaced() {
        val mobileScanner = createMobileScanner()
        val staleSurfaceProducer = Mockito.mock(TextureRegistry.SurfaceProducer::class.java)
        val request = Mockito.mock(SurfaceRequest::class.java)

        mobileScanner.surfaceProducer = staleSurfaceProducer
        val surfaceProvider = mobileScanner.createSurfaceProvider(staleSurfaceProducer)

        // Simulate a fast `stop()` followed by `start()`, which creates a new surface producer.
        mobileScanner.surfaceProducer = Mockito.mock(TextureRegistry.SurfaceProducer::class.java)

        surfaceProvider.onSurfaceRequested(request)

        Mockito.verify(request).willNotProvideSurface()
        Mockito.verifyNoInteractions(staleSurfaceProducer)
    }

    @Test
    fun createSurfaceProvider_providesSurfaceFromActiveSurfaceProducer() {
        val mobileScanner = createMobileScanner()
        val surfaceProducer = Mockito.mock(TextureRegistry.SurfaceProducer::class.java)
        val request = Mockito.mock(SurfaceRequest::class.java)
        val surface = Mockito.mock(Surface::class.java)

        Mockito.`when`(request.resolution).thenReturn(Size(640, 480))
        Mockito.`when`(surfaceProducer.surface).thenReturn(surface)

        mobileScanner.surfaceProducer = surfaceProducer
        mobileScanner.createSurfaceProvider(surfaceProducer).onSurfaceRequested(request)

        Mockito.verify(surfaceProducer).setSize(640, 480)
        Mockito.verify(request).provideSurface(
            Mockito.eq(surface),
            Mockito.any(),
            Mockito.any(),
        )
        Mockito.verify(request, Mockito.never()).willNotProvideSurface()
    }

    @Test
    @androidx.annotation.OptIn(ExperimentalLensFacing::class)
    fun start_continuesWhenAvailableCameraInfosThrows() {
        val activity = Mockito.mock(Activity::class.java)
        val cameraProvider = Mockito.mock(ProcessCameraProvider::class.java)
        @Suppress("UNCHECKED_CAST")
        val cameraProviderFuture = Mockito.mock(ListenableFuture::class.java)
            as ListenableFuture<ProcessCameraProvider>
        val mobileScanner = createMobileScanner(
            activity = activity,
            cameraProviderFactory = { cameraProviderFuture },
        )

        // CameraX can throw while listing the cameras (issue #1872).
        Mockito.`when`(cameraProvider.availableCameraInfos)
            .thenThrow(NullPointerException("CameraInternal.getCameraInfo() on a null object"))
        Mockito.`when`(cameraProviderFuture.get()).thenReturn(cameraProvider)
        Mockito.`when`(activity.mainExecutor).thenReturn(Mockito.mock(Executor::class.java))
        mobileScanner.surfaceProducer = Mockito.mock(TextureRegistry.SurfaceProducer::class.java)

        mobileScanner.start(
            null, false, CameraSelector.DEFAULT_BACK_CAMERA, false, false, DetectionSpeed.NORMAL,
            {}, {}, {}, {}, 250, null, false, null,
        )

        val listener = ArgumentCaptor.forClass(Runnable::class.java)
        Mockito.verify(cameraProviderFuture).addListener(listener.capture(), Mockito.any())
        listener.value.run()

        // Startup carried on past the camera count lookup.
        Mockito.verify(cameraProvider).unbindAll()
    }

    @Test
    fun stop_cancelsAStartThatIsStillWaitingForTheCameraProvider() {
        // The widget stops the scanner before CameraX has loaded the camera provider.
        assertCancelsPendingStart { it.stop(force = true) }
    }

    @Test
    fun stopWithoutForce_cancelsAStartThatIsStillWaitingForTheCameraProvider() {
        assertCancelsPendingStart { it.stop() }
    }

    @Test
    fun dispose_cancelsAStartThatIsStillWaitingForTheCameraProvider() {
        assertCancelsPendingStart { it.dispose() }
    }

    private fun assertCancelsPendingStart(cancel: (MobileScanner) -> Unit) {
        val textureRegistry = Mockito.mock(TextureRegistry::class.java)
        @Suppress("UNCHECKED_CAST")
        val cameraProviderFuture =
            Mockito.mock(ListenableFuture::class.java) as ListenableFuture<ProcessCameraProvider>
        val mobileScanner = createMobileScanner(
            textureRegistry = textureRegistry,
            cameraProviderFactory = { cameraProviderFuture },
        )
        var started = false
        val errors = mutableListOf<Exception>()

        mobileScanner.startWithDefaults(onStarted = { started = true }, onError = { errors.add(it) })

        val listener = ArgumentCaptor.forClass(Runnable::class.java)
        Mockito.verify(cameraProviderFuture).addListener(listener.capture(), Mockito.any())

        cancel(mobileScanner)
        listener.value.run()

        // The camera is not bound and no surface is created, but the start call still gets an answer.
        Mockito.verify(cameraProviderFuture, Mockito.never()).get()
        Mockito.verifyNoInteractions(textureRegistry)
        assertFalse(started)
        assertTrue(errors.single() is AlreadyStopped)
    }

    @Test
    fun stop_clearsTheCameraSoTheScannerReportsItIsStopped() {
        val deviceOrientationListener = Mockito.mock(DeviceOrientationListener::class.java)
        val mobileScanner = createMobileScanner(deviceOrientationListener = deviceOrientationListener)
        mobileScanner.camera = Mockito.mock(Camera::class.java)
        mobileScanner.preview = Mockito.mock(Preview::class.java)

        mobileScanner.stop()

        assertNull(mobileScanner.camera)
        assertNull(mobileScanner.preview)
        assertThrows(AlreadyStopped::class.java) { mobileScanner.stop() }

        // dispose() after stop() doesn't release the camera a second time.
        mobileScanner.dispose()
        Mockito.verify(deviceOrientationListener, Mockito.times(1)).stop()
    }
}
