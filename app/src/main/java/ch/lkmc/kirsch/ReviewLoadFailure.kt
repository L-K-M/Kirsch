package ch.lkmc.kirsch

import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONException

internal enum class ReviewLoadFailure {
    MISSING_FILE,
    DAMAGED_DATA,
    UNREADABLE_IMAGE,
    UNREADABLE_FILE,
    INVALID_CORNERS,
    OUT_OF_MEMORY,
    UNKNOWN,
}

internal class ReviewLoadException(val failure: ReviewLoadFailure, cause: Throwable? = null) : Exception(cause)

internal object ReviewLoadErrors {
    fun classify(error: Throwable): ReviewLoadFailure = when (error) {
        is ReviewLoadException -> error.failure
        is FileNotFoundException -> ReviewLoadFailure.MISSING_FILE
        is JSONException -> ReviewLoadFailure.DAMAGED_DATA
        is OutOfMemoryError -> ReviewLoadFailure.OUT_OF_MEMORY
        is IOException -> ReviewLoadFailure.UNREADABLE_FILE
        else -> ReviewLoadFailure.UNKNOWN
    }
}
