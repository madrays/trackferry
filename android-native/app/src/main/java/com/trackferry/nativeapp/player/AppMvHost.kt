package com.trackferry.nativeapp.player

import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.libraryNumber
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.MvList

/** 把 MV 接到这个应用的播放器、服务端和设置上。 */
internal class AppMvHost(private val app: TrackFerryApp) : MvHost {
    private val token get() = app.serverConfig.value.deviceToken
    private val live get() = !app.serverConfig.value.isSandboxMode && token.isNotBlank()

    override val ability: MvAbility = SystemMvAbility

    override val deck = object : MvDeck {
        override fun song(): MvDeck.Song? {
            val s = app.playbackStore.state.value
            if (s.outputTargetId != "local") return null
            val track = s.currentTrack ?: return null
            return MvDeck.Song(track.id, track.libraryNumber(), s.isPlaying, s.queue.size)
        }
        override fun toggle() = app.playbackController.togglePlayPause()
        override fun next() = app.playbackController.nextTrack()
    }

    override suspend fun list(etag: String): MvList? {
        if (!live) return MvList("", emptySet())
        return app.apiService.mvList(app.activeBaseUrl(), token, etag).getOrThrow()
    }

    override suspend fun items(track: Long): List<MvItem> =
        app.apiService.mvOf(app.activeBaseUrl(), token, track).getOrThrow()

    override fun stream(track: Long, video: Long) = app.apiService.mvStreamUrl(app.activeBaseUrl(), track, video)

    override fun mustAsk() = app.isAwayQualityContext() && !app.preferences.mvAwayAgreed()
    override fun agree() = app.preferences.saveMvAwayAgreed()
    override fun sleepUntil() = app.playbackController.listening.until.value
    override fun tell(text: String) = app.playbackStore.setErrorMessage(text)

    override fun player(track: Track, listener: MvPlayer.Listener, mayPlay: () -> Boolean): MvPlayer =
        ExoMvPlayer(app, app.apiService.okHttpClient(), { token }, track, listener, mayPlay)

    /** 只管选中的那台，而且它正在放的就是这首；纯听模式碰不到音箱。 */
    override fun farOf(track: Long): MvFar? {
        val net = app.networkRepository
        val id = app.playbackStore.state.value.outputTargetId
        if (!live || !net.canUseHomeControl || id == "local") return null
        val target = app.repository.outputTargets.value.firstOrNull { it.id == id } ?: return null
        return when (target.kind) {
            OutputKind.XiaoAi -> {
                val flow = net.liveState.value.onDeck(id) ?: return null
                if (flow.runId <= 0 || flow.trackId != track || flow.phase == "paused") null else SpeakerFar(net, target, flow.runId)
            }
            OutputKind.Tv, OutputKind.Cast -> {
                val now = app.playbackController.tvNow?.takeIf { it.device == id } ?: return null
                if (now.tracks.getOrNull(now.index)?.libraryNumber() != track || !busy(now.phase)) null
                else TvFar(net, target, now.entry) { app.playbackController.tvNow?.takeIf { it.device == id } }
            }
            OutputKind.Local -> null
        }
    }

    private class SpeakerFar(private val net: NetworkRepository, private val target: OutputTarget, private val run: Long) : MvFar {
        override val name = target.name
        override suspend fun stop() { net.pauseSpeakerHandoff(target.id, run).getOrThrow() }
        override suspend fun resume() { net.sendRemoteControl(target, "play").getOrThrow() }
        override suspend fun next() { net.sendRemoteControl(target, "next").getOrThrow() }
        override fun state(): MvFar.State {
            val flow = net.liveState.value.onDeck(target.id) ?: return MvFar.State.GONE
            return if (flow.runId != run) MvFar.State.OTHER else if (flow.phase == "playing") MvFar.State.PLAYING else MvFar.State.HELD
        }
    }

    private class TvFar(
        private val net: NetworkRepository,
        private val target: OutputTarget,
        private val entry: String,
        private val latest: () -> NetworkRepository.TvSnapshot?
    ) : MvFar {
        override val name = target.name
        override suspend fun stop() = send("pause")
        override suspend fun resume() = send("play")
        override suspend fun next() = send("next")
        override fun state(): MvFar.State {
            val now = latest()
            return when {
                now == null || now.phase in setOf("idle", "ended", "error") -> MvFar.State.GONE
                now.entry != entry -> MvFar.State.OTHER
                busy(now.phase) -> MvFar.State.PLAYING
                else -> MvFar.State.HELD
            }
        }

        /** 先取最新的队列版本再发，免得队列改过以后电视不认。 */
        private suspend fun send(action: String) {
            val now = net.tvSnapshot(target.id).getOrThrow()
            check(now.entry == entry) { "已经换了别的歌" }
            net.tvQueueCommand(now, action, now.index).getOrThrow()
        }
    }

    private companion object {
        fun busy(phase: String) = phase == "playing" || phase == "buffering"
    }
}
