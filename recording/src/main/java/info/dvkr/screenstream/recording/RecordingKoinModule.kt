package info.dvkr.screenstream.recording

import info.dvkr.screenstream.recording.internal.AndroidRecordingBackend
import info.dvkr.screenstream.recording.internal.RecordingControllerImpl
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module

public val RecordingKoinModule: Module = module {
    single { RecordingControllerImpl(AndroidRecordingBackend(context = get(), appSettings = get())) } bind (RecordingController::class)
}
