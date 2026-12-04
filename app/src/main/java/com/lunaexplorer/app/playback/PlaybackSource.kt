package com.lunaexplorer.app.playback

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import com.lunaexplorer.app.storage.isMp3
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.isVaultEntry
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackSource private constructor(
    val uri: Uri,
    val dataSources: DataSource.Factory,
    val openChannel: (suspend () -> SeekableByteChannel?)?,
    private val sidecars: MutableMap<Uri, NodeRef>,
    val vaultId: String?,
    val overNetwork: Boolean,
    val openBudgetedChannel: (suspend (ReadBudget) -> SeekableByteChannel?)?,
) {
    constructor(uri: Uri, dataSources: DataSource.Factory, openChannel: (suspend () -> SeekableByteChannel?)? = null) :
        this(uri, dataSources, openChannel, ConcurrentHashMap(), null, false, null)

    fun subtitleUri(ref: NodeRef): Uri = Uri.Builder().scheme("luna-subtitle").authority("playback")
        .appendPath(UUID.randomUUID().toString()).build().also { sidecars[it] = ref }

    companion object {
        fun create(context: Context, providers: ProviderRegistry, entry: Entry): PlaybackSource {
            val provider = providers.provider(entry.ref)
            // A content URI would route back through Luna's own kernel proxy descriptor.
            val vaultId = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
            val item = if (vaultId != null) "vault" else entry.name
            val uri = Uri.Builder().scheme("luna-media").authority("playback").appendPath(item).build()
            val sidecars = ConcurrentHashMap<Uri, NodeRef>()
            val recoverMp3 = Feature.NETWORK !in provider.features && entry.isMp3()
            val storage = DataSource.Factory {
                StorageDataSource(provider, entry.ref, sidecars, uri.takeIf { vaultId != null }, recoverMp3)
            }
            val sources = if (vaultId != null) storage else DefaultDataSource.Factory(context.applicationContext, storage)
            val budgeted = provider as? BudgetedReads
            return PlaybackSource(uri, sources,
                { provider.openChannel(entry.ref) }, sidecars, vaultId, Feature.NETWORK in provider.features,
                budgeted?.let { { budget -> it.openChannel(entry.ref, budget) } })
        }
    }
}
