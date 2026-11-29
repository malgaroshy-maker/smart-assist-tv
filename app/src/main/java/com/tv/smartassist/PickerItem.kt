package com.tv.smartassist

/** One row of the focusable result list (B4). [onPick] performs the action (play / tune / switch input). */
class PickerItem(
    val title: String,
    val subtitle: String = "",
    /** Compact (Posters.pack) or full poster URL; empty = no poster. */
    val poster: String = "",
    /** Movie rows go through the "Resume from 42:10?" prompt before playing. */
    val movie: MovieCatalog.MovieEntry? = null,
    val onPick: suspend () -> TvActionExecutor.ExecutionResult
)
