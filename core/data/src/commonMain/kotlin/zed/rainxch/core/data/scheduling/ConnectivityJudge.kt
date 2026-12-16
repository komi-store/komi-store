package zed.rainxch.core.data.scheduling

fun interface ConnectivityJudge {
    suspend fun judge(): Verdict

    enum class Verdict {
        Online,
        Offline,
    }
}
