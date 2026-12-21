package org.medianexus.music

import kotlinx.coroutines.job

/** Wait for the play log and all account work before a test reuses or removes the folders. */
internal suspend fun AccountGraph.closeAndJoin() {
    close().join() // The play log has its own writer.
    scope.coroutineContext.job.join() // The cancelled account still owns any library copy in progress.
}
