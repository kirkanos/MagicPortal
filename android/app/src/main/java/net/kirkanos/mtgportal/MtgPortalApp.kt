package net.kirkanos.mtgportal

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import net.kirkanos.mtgportal.core.debug.CrashHandler
import net.kirkanos.mtgportal.core.debug.DebugQueue
import net.kirkanos.mtgportal.di.AppContainer
import java.io.File

class MtgPortalApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // First, so a crash while the container is built is reported too.
        val debugQueue = DebugQueue(File(noBackupFilesDir, "debug-events"))
        CrashHandler.install(debugQueue, AppContainer.APP_VERSION)
        container = AppContainer(this, debugQueue)
    }

    // Every AsyncImage uses the container's loader: SVG support and the
    // image-only HTTP client that never carries the upload password.
    override fun newImageLoader(context: PlatformContext): ImageLoader = container.imageLoader
}
