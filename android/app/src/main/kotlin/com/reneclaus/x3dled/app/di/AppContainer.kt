package com.reneclaus.x3dled.app.di

import android.content.Context
import com.reneclaus.x3dled.app.data.GifLibrary
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.data.WledDeviceStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.wled.NsdWledDiscovery
import com.reneclaus.x3dled.app.wled.WledDiscoveryService
import com.reneclaus.x3dled.app.wled.WledRepository
import java.io.File

/**
 * Lightweight dependency container owned by [com.reneclaus.x3dled.app.X3dLedApplication].
 */
open class AppContainer(val appContext: Context) {
    open val wledRepository: WledRepository by lazy { WledRepository() }
    open val wledDiscoveryService: WledDiscoveryService by lazy { NsdWledDiscovery(appContext) }
    open val wledDeviceStore: WledDeviceStore by lazy {
        WledDeviceStore(File(appContext.filesDir, WledDeviceStore.FILE_NAME))
    }
    open val treeProfileStore: TreeProfileStore by lazy { TreeProfileStore(appContext) }
    open val gifLibrary: GifLibrary by lazy { GifLibrary(File(appContext.filesDir, "gifs")) }
    open val playbackController: PlaybackController by lazy {
        PlaybackController(
            appContext = appContext,
            treeProfileStore = treeProfileStore,
            wledRepository = wledRepository
        )
    }
}
