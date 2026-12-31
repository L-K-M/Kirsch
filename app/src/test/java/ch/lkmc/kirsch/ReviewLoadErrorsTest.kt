package ch.lkmc.kirsch

import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewLoadErrorsTest {
    @Test
    fun classifiesMissingAndUnreadableFiles() {
        assertEquals(ReviewLoadFailure.MISSING_FILE, ReviewLoadErrors.classify(FileNotFoundException("missing")))
        assertEquals(ReviewLoadFailure.UNREADABLE_FILE, ReviewLoadErrors.classify(IOException("unreadable")))
        assertEquals(ReviewLoadFailure.OUT_OF_MEMORY, ReviewLoadErrors.classify(OutOfMemoryError()))
    }

    @Test
    fun keepsExplicitLoadFailuresAndFallsBackForUnknownErrors() {
        assertEquals(
            ReviewLoadFailure.INVALID_CORNERS,
            ReviewLoadErrors.classify(ReviewLoadException(ReviewLoadFailure.INVALID_CORNERS)),
        )
        assertEquals(ReviewLoadFailure.UNKNOWN, ReviewLoadErrors.classify(IllegalStateException("hidden")))
    }
}
