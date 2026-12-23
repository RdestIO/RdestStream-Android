package info.dvkr.screenstream.recording.internal

import android.content.ContentResolver
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import androidx.annotation.RequiresApi
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingFolder

private const val MB: Long = 1024 * 1024

/**
 * Files in the SAF tree [treeUri]; every file is created as `<name>.mp4.part` and renamed once finalized.
 * [onFinished] gets each renamed file, from the writer thread.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class SafSegmentFactory(
    context: Context,
    private val treeUri: Uri,
    private val namer: SegmentNamer = SegmentNamer(),
    private val onFinished: (RecordingFile) -> Unit = {},
    private val stallHook: StallHook = StallHook(),
) : SegmentFactory<MediaFormat> {

    private companion object {
        // With video/mp4 the external storage provider would append ".mp4" to a name that ends in ".part"
        // (FileUtils.splitFileName in AOSP; read from source, not yet seen on a device).
        private const val PART_MIME_TYPE = "application/octet-stream"
    }

    private val context: Context = context.applicationContext
    private val resolver: ContentResolver = this.context.contentResolver

    override fun create(): SafSegmentTarget {
        val finalName = namer.next(System.currentTimeMillis())
        val partName = SegmentNaming.partName(finalName)
        val document = try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            DocumentsContract.createDocument(resolver, parent, PART_MIME_TYPE, partName)
        } catch (cause: Exception) {
            throw notCreated("createDocument($partName)", cause)
        } ?: throw notCreated("createDocument($partName)", null)

        val descriptor = try {
            resolver.openFileDescriptor(document, "rw")
        } catch (cause: Exception) {
            deleteQuietly(document)
            throw notCreated("openFileDescriptor($partName)", cause)
        } ?: run {
            deleteQuietly(document)
            throw notCreated("openFileDescriptor($partName)", null)
        }

        val target = SafSegmentTarget(resolver, document, descriptor, finalName, onFinished, stallHook)
        val free = target.availableBytes()
        if (free != null && FreeSpace.isEnough(free).not()) {
            target.discard()
            throw RecordingFailure(RecordingError.NO_SPACE, "Free space ${free / MB} MB")
        }
        XLog.i(getLog("create", "$partName (free ${free?.div(MB)} MB)"))
        return target
    }

    // Asks the provider about the folder only after a failure: on the module thread at a start, on the writer thread at a rotation.
    private fun notCreated(step: String, cause: Exception?): RecordingFailure =
        FolderFailure.fileNotCreated(step, cause) { RecordingFolder.access(context, treeUri) }

    private fun deleteQuietly(document: Uri) {
        runCatching { DocumentsContract.deleteDocument(resolver, document) }
            .onFailure { XLog.w(getLog("deleteQuietly", "$document: ${it.message}")) }
    }
}

/** One MP4 written through MediaMuxer on the document's descriptor. Writer thread only, except creation. */
@RequiresApi(Build.VERSION_CODES.O)
internal class SafSegmentTarget(
    private val resolver: ContentResolver,
    private val document: Uri,
    private val descriptor: ParcelFileDescriptor,
    private val finalName: String,
    private val onFinished: (RecordingFile) -> Unit,
    private val stallHook: StallHook,
) : SegmentTarget<MediaFormat> {

    override val name: String = SegmentNaming.partName(finalName)

    private val bufferInfo = MediaCodec.BufferInfo()
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var closed = false
    private var videoSamples = 0L
    private var audioSamples = 0L
    private var bytes = 0L

    override fun availableBytes(): Long? = try {
        val stat = Os.fstatvfs(descriptor.fileDescriptor)
        FreeSpace.availableBytes(stat.f_bavail, stat.f_frsize)
    } catch (cause: Exception) {
        XLog.w(getLog("availableBytes", "$name: ${cause.message}"))
        null
    }

    override fun start(videoFormat: MediaFormat, audioFormat: MediaFormat?) {
        val muxer = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        this.muxer = muxer
        videoTrack = muxer.addTrack(videoFormat)
        audioTrack = if (audioFormat != null) muxer.addTrack(audioFormat) else -1
        muxer.start()
        XLog.i(getLog("start", "$name video=$videoFormat audio=${audioFormat ?: "none"}"))
    }

    override fun writeVideo(sample: EncodedSample) {
        write(videoTrack, sample, if (sample.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        videoSamples++
    }

    override fun writeAudio(sample: EncodedSample) {
        if (audioTrack < 0) return
        write(audioTrack, sample, 0)
        audioSamples++
    }

    private fun write(track: Int, sample: EncodedSample, flags: Int) {
        val muxer = checkNotNull(muxer) { "$name not started" }
        stallHook.beforeIo()
        bufferInfo.set(sample.data.position(), sample.size, sample.ptsUs, flags)
        muxer.writeSampleData(track, sample.data, bufferInfo)
        bytes += sample.size
    }

    override fun finish(): Boolean {
        if (closed) return true
        val muxer = this.muxer
        if (muxer == null) {
            discard()
            return true
        }
        closed = true
        var ok = true
        stallHook.beforeIo()
        runCatching { muxer.stop() }.onFailure {
            ok = false
            XLog.e(getLog("finish", "$name: muxer.stop: ${it.message}"), it)
        }
        runCatching { muxer.release() }
        runCatching { descriptor.close() }.onFailure {
            ok = false
            XLog.e(getLog("finish", "$name: close: ${it.message}"), it)
        }
        XLog.i(getLog("finish", "$name ok=$ok video=$videoSamples audio=$audioSamples bytes=$bytes"))
        if (ok.not()) return false

        val renamed = try {
            DocumentsContract.renameDocument(resolver, document, finalName)
        } catch (cause: Exception) {
            XLog.w(getLog("finish", "Rename to $finalName failed, left as $name: ${cause.message}"), cause)
            return true
        }
        if (renamed == null) {
            XLog.w(getLog("finish", "Rename to $finalName returned null; left as $name"))
            return true
        }
        announce(renamed)
        return true
    }

    // The size comes from the provider, as in RecordingFolder.list: `bytes` counts sample data only.
    private fun announce(renamed: Uri) {
        runCatching {
            val file = RecordingFolder.describe(resolver, renamed)
            if (file == null) XLog.w(getLog("announce", "$finalName not announced: $renamed has no recording name or size"))
            else onFinished(file)
        }.onFailure { XLog.w(getLog("announce", "$finalName not announced: ${it.message}"), it) }
    }

    override fun discard() {
        if (closed) return
        closed = true
        muxer?.let { runCatching { it.release() } }
        runCatching { descriptor.close() }
        runCatching { DocumentsContract.deleteDocument(resolver, document) }
            .onFailure { XLog.w(getLog("discard", "$name: ${it.message}")) }
        XLog.i(getLog("discard", name))
    }
}
