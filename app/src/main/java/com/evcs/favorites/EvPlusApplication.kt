package com.evcs.favorites

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.evcs.favorites.data.network.AppOkHttpClientProvider
import com.evcs.favorites.data.network.EvcsMediaRefererInterceptor
import com.evcs.favorites.di.AppContainer
import com.evcs.favorites.di.DefaultAppContainer
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.AppCheckProviderFactory
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class EvPlusApplication : Application(), ImageLoaderFactory {

    val appContainer: AppContainer by lazy { DefaultAppContainer.getInstance(this) }
 
    override fun onCreate() {
        super.onCreate()
        initFirebaseAppCheckSafely()
        CoroutineScope(Dispatchers.IO).launch {
            AppOkHttpClientProvider.installDiskCache(cacheDir.resolve("http_cache"))
        }
    }

    private fun initFirebaseAppCheckSafely() {
        runCatching {
            if (FirebaseApp.getApps(this).isEmpty()) {
                FirebaseApp.initializeApp(this)
            }
            if (FirebaseApp.getApps(this).isNotEmpty()) {
                val factory: AppCheckProviderFactory = if (BuildConfig.DEBUG) {
                    runCatching {
                        val clazz = Class.forName("com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory")
                        clazz.getMethod("getInstance").invoke(null) as AppCheckProviderFactory
                    }.getOrElse { PlayIntegrityAppCheckProviderFactory.getInstance() }
                } else {
                    PlayIntegrityAppCheckProviderFactory.getInstance()
                }
                FirebaseAppCheck.getInstance().installAppCheckProviderFactory(factory)
            }
        }
    }

    override fun getCacheDir(): File {
        return runCatching { super.getCacheDir() }.getOrNull()
            ?: File(System.getProperty("java.io.tmpdir", "/tmp"), "evplus_cache").apply { mkdirs() }
    }

    companion object {
        const val COIL_MEMORY_CACHE_PERCENT = 0.15
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(COIL_MEMORY_CACHE_PERCENT) // 15% of available JVM heap
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(50L * 1024 * 1024) // 50 MB
                    .build()
            }
            // Share OkHttp connection pool and thread dispatcher, but strip OkHttp's disk cache
            // to prevent double-caching (Coil 2.x manages disk storage via its own DiskCache)
            .callFactory {
                AppOkHttpClientProvider.getSharedClient()
                    .newBuilder()
                    .cache(null)
                    .addNetworkInterceptor(EvcsMediaRefererInterceptor())
                    .build()
            }
            .respectCacheHeaders(false) // Cache images regardless of missing/short CDN cache headers
            .crossfade(true)
            .build()
    }
}
