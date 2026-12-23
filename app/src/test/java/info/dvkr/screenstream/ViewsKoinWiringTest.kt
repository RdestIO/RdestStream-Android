package info.dvkr.screenstream

import android.content.Context
import android.content.ContextWrapper
import info.dvkr.screenstream.common.CommonKoinModule
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabViewModel
import info.dvkr.screenstream.ui.tabs.preview.ViewsViewModel
import info.dvkr.screenstream.ui.viewer.ViewEditorViewModel
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * Everything the Preview tab's view models are built from resolves from the app's modules. The view models themselves are not built: they
 * start work on `viewModelScope`, which has no main thread here.
 */
class ViewsKoinWiringTest {

    private val dir: File = Files.createTempDirectory("koin-views").toFile()

    // The settings stores find their files through these two calls.
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }

    private val koin = koinApplication(createEagerInstances = false) {
        allowOverride(false)
        modules(module { single<Context> { context } }, CommonKoinModule, AppKoinModule)
    }.koin

    @AfterTest fun tearDown() {
        koin.close()
        dir.deleteRecursively()
    }

    @Test fun everyParameterOfTheViewsViewModelsResolves() {
        listOf(PreviewTabViewModel::class.java, ViewsViewModel::class.java, ViewEditorViewModel::class.java).forEach { model ->
            model.constructors.single().parameterTypes.forEach { type -> koin.get<Any>(type.kotlin) }
        }
    }

    @Test fun theListAndTheEditorShareOneRequest() = assertSame(koin.get<ViewEditorRequest>(), koin.get<ViewEditorRequest>())
}
