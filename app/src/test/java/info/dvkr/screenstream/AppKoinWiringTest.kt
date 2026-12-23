package info.dvkr.screenstream

import android.content.Context
import android.content.ContextWrapper
import info.dvkr.screenstream.auth.AuthSession
import info.dvkr.screenstream.auth.AuthStore
import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.auth.OidcClient
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.settings.SettingsSecretsFactory
import info.dvkr.screenstream.identity.InstallIdStore
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.upload.UploadApi
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.grid.ViewGridController
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class AppKoinWiringTest {

    private val koin = koinApplication(createEagerInstances = false) {
        allowOverride(false)
        modules(module { single<Context> { ContextWrapper(null) } }, AppKoinModule)
    }.koin

    @AfterTest fun tearDown() = koin.close()

    @Test fun theThreeServerClientsResolve() {
        koin.get<PairingApi>()
        koin.get<UploadApi>()
        koin.get<AppUpdateApi>()
    }

    // m10: one ServerUrlPolicy reaches every server client, the login and its identity provider included. Its http flag is
    // BuildConfig.DEBUG, which only a release build can check: the unit tests run the debug variant.
    @Test fun oneServerUrlPolicyReachesEveryServerClient() {
        val policy = koin.get<ServerUrlPolicy>()
        listOf(
            koin.get<PairingApi>().serverUrlPolicy, koin.get<ViewerApi>().serverUrlPolicy, koin.get<UploadApi>().serverUrlPolicy,
            koin.get<AppUpdateApi>().serverUrlPolicy, koin.get<OidcClient>().policy, koin.get<AuthSession>().policy
        ).forEach { assertSame(policy, it) }
        koin.get<SettingsSecretsFactory>()
    }

    @Test fun oneInstallIdStoreServesTheProcess() {
        assertSame(koin.get<InstallIdStore>(), koin.get<InstallIdStore>())
    }

    @Test fun theViewerClientResolves() {
        koin.get<ViewerApi>()
    }

    @Test fun theLoginClientsResolve() {
        koin.get<AuthSession>()
        assertSame(koin.get<AuthStore>(), koin.get<AuthStore>())
        assertSame(koin.get<OidcClient>(), koin.get<OidcClient>())
        assertSame(koin.get<AuthSession>(), koin.get<AuthorizedCalls>())
    }

    // Creating the controller creates no player and starts nothing.
    @Test fun thePreviewControllerResolves() {
        assertSame(koin.get<StreamPreviewController>(), koin.get<StreamPreviewController>())
        assertNull(koin.get<StreamPreviewController>().ui.value)
    }

    // One controller for the process, whatever recreates the activity; creating it makes no grid player and opens no grid.
    @Test fun theGridControllerResolves() {
        assertSame(koin.get<ViewGridController>(), koin.get<ViewGridController>())
        assertNull(koin.get<ViewGridController>().state.value)
    }
}
