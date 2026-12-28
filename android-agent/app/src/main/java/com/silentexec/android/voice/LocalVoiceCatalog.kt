package com.silentexec.android.voice

/** Local metadata only, never used as dispatch authority; playback rechecks the active voice. */
internal data class LocalVoiceOption(val name: String, val language: String)

internal sealed interface LocalVoiceCatalog {
    data object Initializing : LocalVoiceCatalog
    data object Checking : LocalVoiceCatalog
    data object EngineUnavailable : LocalVoiceCatalog
    data object QueryUnavailable : LocalVoiceCatalog
    data class Ready(val english: Group, val arabic: Group) : LocalVoiceCatalog

    data class Group(val count: Int, val options: List<LocalVoiceOption>)

    companion object {
        private const val MAX_PER_LANGUAGE = 8

        fun beforeRead(readiness: LocalPlaybackSession.Readiness): LocalVoiceCatalog = when (readiness) {
            LocalPlaybackSession.Readiness.INITIALIZING -> Initializing
            LocalPlaybackSession.Readiness.READY -> Checking
            LocalPlaybackSession.Readiness.FAILED, LocalPlaybackSession.Readiness.DESTROYED -> EngineUnavailable
        }

        /** No engine access before READY. A null/failed metadata query is not evidence of no voices. */
        fun read(
            readiness: LocalPlaybackSession.Readiness,
            selectedName: String,
            query: () -> List<LocalVoiceOption>?,
        ): LocalVoiceCatalog {
            if (readiness != LocalPlaybackSession.Readiness.READY) return beforeRead(readiness)
            val entries = runCatching(query).getOrNull() ?: return QueryUnavailable
            fun group(language: String): Group {
                val matching = entries.filter { it.language == language }.distinctBy { it.name }.sortedBy { it.name }
                val visible = matching.take(MAX_PER_LANGUAGE)
                val selected = matching.firstOrNull { it.name == selectedName }
                val options = if (selected != null && selected !in visible) {
                    visible.dropLast(1) + selected
                } else visible
                return Group(matching.size, options)
            }
            return Ready(group("en"), group("ar"))
        }
    }
}
