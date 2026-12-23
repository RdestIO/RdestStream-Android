package info.dvkr.screenstream.common.update

import info.dvkr.screenstream.common.update.UpdateCacheReconciler.CachedArchive
import info.dvkr.screenstream.common.update.UpdateCacheReconciler.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdateCacheReconcilerTest {

    private companion object {
        const val OUR_PACKAGE = "pl.rdest.screenstream"

        // The device the defect was found on: 1.3.2 installed, a verified 1.3.3 APK left in the cache.
        const val INSTALLED_CODE = 23L
        const val INSTALLED_NAME = "1.3.2"
    }

    private fun archive(
        path: String,
        packageName: String? = OUR_PACKAGE,
        versionCode: Int = 24,
        versionName: String = "1.3.3",
        sizeBytes: Long = 38_250_138L,
        signedByInstalledSigner: Boolean = true
    ) = CachedArchive(
        path = path,
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        sizeBytes = sizeBytes,
        signedByInstalledSigner = signedByInstalledSigner
    )

    private fun reconcile(vararg archives: CachedArchive) = UpdateCacheReconciler.reconcile(
        installedPackageName = OUR_PACKAGE,
        installedVersionCode = INSTALLED_CODE,
        installedVersionName = INSTALLED_NAME,
        archives = archives.toList()
    )

    // --- the case the defect is about --------------------------------------------------------------

    @Test
    fun aNewerArchiveSignedByUsIsRestored() {
        // Exactly the file the install flow's process death orphaned: it must be offered again, not
        // downloaded a second time.
        val ours = archive("/cache/updates/rdeststream-1.3.3.apk")
        val plan = reconcile(ours)
        assertEquals(ours, plan.restore)
        assertEquals(emptyList(), plan.discard)
    }

    @Test
    fun theArchiveTheAppHasCaughtUpWithIsDeleted() {
        // The post-install leftover: the app IS 1.3.3 now, so the 38 MB file has no purpose left.
        val plan = UpdateCacheReconciler.reconcile(
            installedPackageName = OUR_PACKAGE,
            installedVersionCode = 24L,
            installedVersionName = "1.3.3",
            archives = listOf(archive("/cache/updates/rdeststream-1.3.3.apk"))
        )
        assertNull(plan.restore)
        assertEquals(listOf(Reason.NotNewer), plan.discard.map { it.reason })
        assertEquals("/cache/updates/rdeststream-1.3.3.apk", plan.discard.single().archive.path)
    }

    @Test
    fun anOlderArchiveIsDeleted() {
        val plan = reconcile(archive("/cache/updates/old.apk", versionCode = 21, versionName = "1.3.0"))
        assertNull(plan.restore)
        assertEquals(listOf(Reason.NotNewer), plan.discard.map { it.reason })
    }

    @Test
    fun nothingInTheCacheRestoresNothing() {
        val plan = reconcile()
        assertNull(plan.restore)
        assertEquals(emptyList(), plan.discard)
    }

    // --- the authenticity gate, re-run on a file that outlived the process -------------------------

    @Test
    fun anUnparseableFileIsDeleted() {
        // A partial download, a directory, anything the package manager will not parse: null packageName.
        val plan = reconcile(archive("/cache/updates/rdeststream-1.3.3.apk", packageName = null))
        assertNull(plan.restore)
        assertEquals(listOf(Reason.NotAnArchive), plan.discard.map { it.reason })
    }

    @Test
    fun anArchiveWithABlankPackageNameIsDeleted() {
        val plan = reconcile(archive("/cache/updates/blank.apk", packageName = " "))
        assertNull(plan.restore)
        assertEquals(listOf(Reason.NotAnArchive), plan.discard.map { it.reason })
    }

    @Test
    fun anArchiveOfAnotherAppIsDeleted() {
        val plan = reconcile(archive("/cache/updates/other.apk", packageName = "com.example.other"))
        assertNull(plan.restore)
        assertEquals(listOf(Reason.ForeignPackage), plan.discard.map { it.reason })
    }

    @Test
    fun anArchiveSignedBySomebodyElseIsDeleted() {
        // The check a hostile server cannot pass, and the one reason never to trust a surviving file.
        val plan = reconcile(archive("/cache/updates/rdeststream-1.3.3.apk", signedByInstalledSigner = false))
        assertNull(plan.restore)
        assertEquals(listOf(Reason.ForeignSigner), plan.discard.map { it.reason })
    }

    @Test
    fun theReasonIsTheFirstCheckThatFails() {
        // A foreign, unsigned, older archive is reported as foreign: the checks are ordered from "what is
        // this file" to "is it worth offering", so the log names the real problem.
        val plan = reconcile(
            archive(
                "/cache/updates/other.apk",
                packageName = "com.example.other",
                versionCode = 1,
                versionName = "0.1",
                signedByInstalledSigner = false
            )
        )
        assertEquals(listOf(Reason.ForeignPackage), plan.discard.map { it.reason })
    }

    // --- version comparison is UpdatePolicy's, not a second opinion --------------------------------

    @Test
    fun versionNamesDecideWhenNoCodeIsKnown() {
        val plan = UpdateCacheReconciler.reconcile(
            installedPackageName = OUR_PACKAGE,
            installedVersionCode = 0L,
            installedVersionName = "1.9.9",
            archives = listOf(archive("/cache/updates/a.apk", versionCode = 0, versionName = "1.10.0"))
        )
        assertEquals("/cache/updates/a.apk", plan.restore?.path)
    }

    @Test
    fun anArchiveWithNoComparableVersionIsDeleted() {
        // No code and a name nothing can order ("1.3.3-rc1", ""): refusing to guess means deleting it,
        // never offering an install we cannot justify.
        val plan = UpdateCacheReconciler.reconcile(
            installedPackageName = OUR_PACKAGE,
            installedVersionCode = 0L,
            installedVersionName = "1.3.2",
            archives = listOf(
                archive("/cache/updates/rc.apk", versionCode = 0, versionName = "1.3.3-rc1"),
                archive("/cache/updates/nameless.apk", versionCode = 0, versionName = "")
            )
        )
        assertNull(plan.restore)
        assertEquals(listOf(Reason.NotNewer, Reason.NotNewer), plan.discard.map { it.reason })
    }

    // --- several survivors: one install is offered, not a pile ------------------------------------

    @Test
    fun theNewestSurvivorIsKeptAndTheOthersDeleted() {
        val older = archive("/cache/updates/rdeststream-1.3.3.apk", versionCode = 24, versionName = "1.3.3")
        val newest = archive("/cache/updates/rdeststream-1.4.0.apk", versionCode = 26, versionName = "1.4.0")
        val middle = archive("/cache/updates/rdeststream-1.3.9.apk", versionCode = 25, versionName = "1.3.9")

        val plan = reconcile(older, newest, middle)
        assertEquals(newest, plan.restore)
        assertEquals(setOf(older.path, middle.path), plan.discard.map { it.archive.path }.toSet())
        assertEquals(setOf(Reason.Superseded), plan.discard.map { it.reason }.toSet())
    }

    @Test
    fun equalSurvivorsKeepTheFirstOne() {
        // Two files describing the same build are interchangeable, so directory order decides and the
        // other one still goes.
        val first = archive("/cache/updates/first.apk")
        val second = archive("/cache/updates/second.apk")
        val plan = reconcile(first, second)
        assertEquals(first, plan.restore)
        assertEquals(listOf(second.path), plan.discard.map { it.archive.path })
    }

    @Test
    fun everyFileIsEitherRestoredOrDeleted() {
        // The invariant the caller depends on: nothing in the directory is silently left behind.
        val archives = listOf(
            archive("/cache/updates/rdeststream-1.3.3.apk"),
            archive("/cache/updates/rdeststream-1.4.0.apk", versionCode = 26, versionName = "1.4.0"),
            archive("/cache/updates/partial.apk.tmp", packageName = null),
            archive("/cache/updates/other.apk", packageName = "com.example.other"),
            archive("/cache/updates/hostile.apk", signedByInstalledSigner = false),
            archive("/cache/updates/old.apk", versionCode = 20, versionName = "1.2.7")
        )
        val plan = UpdateCacheReconciler.reconcile(
            installedPackageName = OUR_PACKAGE,
            installedVersionCode = INSTALLED_CODE,
            installedVersionName = INSTALLED_NAME,
            archives = archives
        )
        assertEquals("/cache/updates/rdeststream-1.4.0.apk", plan.restore?.path)
        assertEquals(archives.size, plan.discard.size + 1)
        assertEquals(
            archives.map { it.path }.toSet(),
            plan.discard.map { it.archive.path }.toSet() + setOfNotNull(plan.restore?.path)
        )
    }
}
