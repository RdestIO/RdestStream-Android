package info.dvkr.screenstream.upload

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.SettingsStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Typed DataStore with the upload records; a separate file from `app_settings`, so it is not part of the backup. */
internal class UploadStore(context: Context) {

    private val dataStore: DataStore<UploadRecords> = DataStoreFactory.create(
        serializer = UploadRecordsSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { ex -> XLog.e(ex); UploadRecords() },
        produceFile = { File(context.filesDir, "datastore/recording_uploads.json") }
    )

    private val holder: SettingsStateHolder<UploadRecords> = SettingsStateHolder(UploadRecords())

    /** The empty default until [loaded]. */
    val records: StateFlow<UploadRecords> = holder.data

    val loaded: StateFlow<Boolean> = holder.loaded

    init {
        dataStore.data
            .catch { cause ->
                XLog.e(this@UploadStore.getLog("getCatching"), cause)
                if (cause is IOException) emit(UploadRecords()) else throw cause
            }
            .onEach { holder.publish(it) }
            .launchIn(CoroutineScope(Dispatchers.IO))
    }

    suspend fun current(): UploadRecords = dataStore.data.first()

    suspend fun update(transform: (UploadRecords) -> UploadRecords): UploadRecords =
        withContext(NonCancellable + Dispatchers.IO) { dataStore.updateData(transform) }
}
