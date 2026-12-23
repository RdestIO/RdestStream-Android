package info.dvkr.screenstream.common.update

/**
 * What to do with the APKs left in the update cache, decided without touching Android or the disk.
 *
 * The in-app update state is memory-only, and the Android install flow kills this process twice: once
 * when the user grants "install unknown apps" from the system settings screen, and again when the
 * install itself replaces the app. Both times a downloaded, fully verified APK stays in
 * `cacheDir/updates` while the state that knew about it is gone - so the user was asked to download the
 * same tens of megabytes again, and the leftover file was never cleaned up after a successful update.
 *
 * So on every controller start the cache is reconciled with reality: each file is re-attributed from the
 * ARCHIVE itself (package name, signer, version) and this decides which one - if any - is still a
 * pending install worth restoring, and which ones are garbage to delete.
 *
 * Pure and total: no input makes [reconcile] throw, because it is called from a controller whose
 * contract is to never throw into its callers. The Android half (`getPackageArchiveInfo`, `SigningInfo`,
 * `File.delete`) stays in :app.
 */
public object UpdateCacheReconciler {

    /**
     * One file found in the update cache, as the package manager describes it.
     *
     * [packageName] is null when the file could not be parsed as a package archive at all (a partial
     * download, a directory, something else entirely). [versionCode] is 0 and [versionName] blank when
     * the archive declares none. [signedByInstalledSigner] is the result of
     * [ApkSignatureMatcher.sameSigners] against the installed app's signers - false whenever
     * either side was unreadable, because "cannot tell" must never mean "install it".
     */
    public data class CachedArchive(
        public val path: String,
        public val packageName: String?,
        public val versionCode: Int,
        public val versionName: String,
        public val sizeBytes: Long,
        public val signedByInstalledSigner: Boolean
    )

    /** Why a cached file is not a pending install. Reported so the log says what was deleted and why. */
    public enum class Reason {
        /** The package manager would not parse it: a partial download, a directory, not an APK. */
        NotAnArchive,

        /** It declares a different `packageName`: it is not an update of THIS app. */
        ForeignPackage,

        /** None of its signing certificates is one of the installed app's signers. */
        ForeignSigner,

        /**
         * It is not strictly newer than the installed build ([UpdatePolicy.isNewer]). This is the
         * post-install leftover: once the app IS the version it downloaded, the file has no purpose
         * left. Also covers an archive whose version cannot be compared at all.
         */
        NotNewer,

        /** It survived every check but another surviving archive is newer, so only that one is kept. */
        Superseded
    }

    public data class Discard(public val archive: CachedArchive, public val reason: Reason)

    /**
     * [restore] is the single archive that is still a pending install (null when none is), and [discard]
     * is every other file, each with the reason it is garbage. Together they account for every input.
     */
    public data class Plan(
        public val restore: CachedArchive?,
        public val discard: List<Discard>
    )

    /**
     * Which cached archive - at most one - may be offered to the user again, and which files must go.
     *
     * An archive is restorable only when all four hold, in this order:
     * 1. it parses as a package archive;
     * 2. its `packageName` is [installedPackageName];
     * 3. it is signed by one of the installed app's signers;
     * 4. it is strictly newer than the installed build ([UpdatePolicy.isNewer]).
     *
     * (1)-(3) are exactly the authenticity gate a fresh download has to clear, re-run here because
     * nothing about a file that outlived the process can be taken on trust. (4) is what makes the check
     * self-cleaning: the APK the user just installed is no longer newer, so it is deleted rather than
     * offered again forever.
     *
     * When several archives survive, the newest wins and the rest are [Reason.Superseded] - the user is
     * offered one install, not a pile. Ties keep the first in [archives] (the caller's directory order),
     * because two files describing the same build are interchangeable.
     */
    public fun reconcile(
        installedPackageName: String,
        installedVersionCode: Long,
        installedVersionName: String,
        archives: List<CachedArchive>
    ): Plan {
        val discard = ArrayList<Discard>(archives.size)
        val survivors = ArrayList<CachedArchive>(archives.size)

        for (archive in archives) {
            val reason = archive.rejectionReason(installedPackageName, installedVersionCode, installedVersionName)
            if (reason == null) survivors.add(archive) else discard.add(Discard(archive, reason))
        }

        var newest: CachedArchive? = null
        for (candidate in survivors) {
            val current = newest
            if (current == null) {
                newest = candidate
                continue
            }
            // Reuses the one version comparison this feature has, asking it "is the candidate newer than
            // the best so far?" instead of inventing a second ordering that could disagree with it.
            val candidateIsNewer = UpdatePolicy.isNewer(
                installedCode = current.versionCode.toLong(),
                installedName = current.versionName,
                availableCode = candidate.versionCode,
                availableName = candidate.versionName
            )
            if (candidateIsNewer) {
                discard.add(Discard(current, Reason.Superseded))
                newest = candidate
            } else {
                discard.add(Discard(candidate, Reason.Superseded))
            }
        }

        return Plan(restore = newest, discard = discard)
    }

    /** Null when [this] is a restorable pending install; otherwise the first check it fails. */
    private fun CachedArchive.rejectionReason(
        installedPackageName: String,
        installedVersionCode: Long,
        installedVersionName: String
    ): Reason? {
        if (packageName.isNullOrBlank()) return Reason.NotAnArchive
        if (packageName != installedPackageName) return Reason.ForeignPackage
        if (signedByInstalledSigner.not()) return Reason.ForeignSigner
        val newer = UpdatePolicy.isNewer(
            installedCode = installedVersionCode,
            installedName = installedVersionName,
            availableCode = versionCode,
            availableName = versionName
        )
        if (newer.not()) return Reason.NotNewer
        return null
    }
}
