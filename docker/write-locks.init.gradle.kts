// Init script of the lockfiles target in docker/Dockerfile.build, which the weekly vulnerability
// scan runs: with --write-locks, each configuration that the build resolves gets its resolved
// versions written to <module>/gradle.lockfile. The repository commits no lock files.
allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}
