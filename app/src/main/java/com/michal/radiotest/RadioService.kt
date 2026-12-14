package com.michal.radiotest

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import android.media.AudioManager
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.collect.ImmutableList
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import android.net.Uri
import android.util.Log
import com.google.common.util.concurrent.ListenableFuture
import java.time.LocalDate
import java.security.SecureRandom
import java.util.Locale

const val KOMENDA_GRAJ = "graj"          // argument "id" = id stacji (tryb ręczny)
const val KOMENDA_LOSUJ = "losuj"        // gra stację z losowania (dzienny albo auto)
const val KOMENDA_STOP = "stop"          // przycisk Stop w powiadomieniu
private const val ID_KORZEN = "korzen"
private const val ID_LOSUJ = "losuj"
private const val TIK_S = 5
/** Stacje, które łączą się jak Python (bez wstawianych reklam): Disco Radio (revma), Eska 2 (smcdn). */
private val HOSTY_JAK_PYTHON = listOf("revma.com", "smcdn.pl")
const val UA_PYTHON = "Python-urllib/3.12"
private val WZNOW_ODSTEPY_S = longArrayOf(2, 5, 15, 60, 120)
// przełączanie na RMF24 (jak w skrypcie)
private const val COFNIJ_BLOKOW = 1
private const val KONIEC_MOWY_S = 20f

/** Stan losowania, wspólny dla usługi i ekranu (SharedPreferences). */
object StanLosowania {
    fun prefs(c: Context) = c.getSharedPreferences("losowanie_stan", Context.MODE_PRIVATE)
    fun trybAuto(c: Context) = prefs(c).getBoolean("auto", false)
    fun ustawAuto(c: Context, auto: Boolean) = prefs(c).edit().putBoolean("auto", auto).apply()
    fun autoSek(c: Context) = prefs(c).getInt("auto_sek", 0)
    /** Tryb auto: zmiana stacji po tylu minutach. */
    fun autoMin(c: Context) = prefs(c).getInt("auto_min", 60)
    fun ustawAutoMin(c: Context, m: Int) = prefs(c).edit().putInt("auto_min", m.coerceIn(1, 1440)).apply()
    /** true = czas względny (nie liczą się minuty RMF24), false = bezwzględny (liczy się też RMF24). */
    fun wzgledny(c: Context) = prefs(c).getBoolean("wzgledny", true)
    fun ustawWzgledny(c: Context, w: Boolean) = prefs(c).edit().putBoolean("wzgledny", w).apply()
    fun losujeTeraz(c: Context) = prefs(c).getBoolean("aktywne", false)
}

/** Odtwarzanie w tle: powiadomienie i sterowanie z ekranu blokady robi Media3. */
class RadioService : MediaLibraryService() {
    private var sesja: MediaLibrarySession? = null
    private lateinit var player: ExoPlayer
    private var obecna: Stacja? = null
    /** Nowa stacja ładowana w tle do przenikania. */
    private var oczekujacy: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val los = SecureRandom()
    private var proby = 0
    private var ostatniZapis = 0L

    private val prefs get() = StanLosowania.prefs(this)
    private val atrybuty = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    // Spotify: gdy gra, ExoPlayer odtwarza ciszę (bez przejmowania fokusu dźwięku),
    // a pauza/stop z aplikacji i powiadomienia są przekazywane do Spotify.
    private var trybSpotify = false
    private var spotifyPauza = false
    /** Spotify już grało w tej sesji (żeby nie brać pauzy przed startem za zatrzymanie). */
    private var spotifyGralo = false
    /** Spotify zatrzymane z zewnątrz (np. wyjście z auta, rozłączenie Bluetooth): pauzujemy całość,
     *  żeby nasłuch nie włączył potem RMF24 z głośnika telefonu. */
    private val sprawdzPauzeSpotify = Runnable {
        if (spotifyPauza && trybSpotify && !trybRmf && player.playWhenReady) {
            LogMowy.dodaj("Spotify zatrzymane z zewnątrz → pauza aplikacji")
            player.pause()
        }
    }
    /** Czas ostatniego naszego polecenia start/wznów dla Spotify i liczba ponowień po nagłym zatrzymaniu. */
    private var spotifyKomendaMs = 0L
    private var spotifyPonowienia = 0
    private var spotifyPonowaMs = 0L
    /** Ostatni zgłoszony stan Spotify (do wpisów w logu tylko przy zmianie). */
    private var spotifyStanLog: Boolean? = null
    private val logStoi = Runnable {
        if (spotifyPauza && trybSpotify && !trybRmf && spotifyStanLog != true) {
            spotifyStanLog = true
            LogMowy.dodaj("Spotify: stoi")
        }
    }
    private val ponowSpotify = Runnable {
        if (spotifyPauza && trybSpotify && !trybRmf && player.playWhenReady)
            naSpotify { it.playerApi.resume() }
    }
    private var spotify: SpotifyAppRemote? = null
    private var spotifyUtwor = ""
    /** Okładka bieżącego utworu (radio: z Deezer/iTunes, Spotify: z App Remote); null = logo stacji. */
    @Volatile private var okladka: ByteArray? = null

    // Etap 3: nasłuch RMF24, YAMNet i przełączanie na RMF24 w czasie mowy
    private val nasluch by lazy { Nasluch(this) { naBlok(it) } }
    private val rmf by lazy { OdtwarzaczRmf(nasluch).also { it.naCel = { wrocZRmf() } } }
    private var trybRmf = false
    private var powrotUstawiony = false
    private val bloki = HashMap<Int, Blok>()
    private var ostatniWerdykt = "?"
    private var glosnoscGlowna = 1f

    private fun nasluchStart() {
        if (!UstMowy.wlaczone(this)) { nasluch.stop(); return }
        if (!nasluch.dziala) { bloki.clear(); ostatniWerdykt = "?" }
        nasluch.start()
    }

    private fun naBlok(b: Blok) {
        bloki[b.nr] = b
        bloki.keys.filter { it < b.nr - 15 }.forEach { bloki.remove(it) }
        val poprzedni = ostatniWerdykt
        ostatniWerdykt = b.werdykt
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (rozmowa()) return   // w czasie rozmowy telefonicznej nie przełączamy na RMF24
        if (b.werdykt == "MOWA" && poprzedni != "MOWA" && !trybRmf) wejdzNaRmf(b.seriaStart)
        else if (b.werdykt == "MUZYKA" && poprzedni != "MUZYKA" && trybRmf) ustawPowrot(b.seriaStart)
    }

    private fun sr() = nasluch.srBufora

    private fun wejdzNaRmf(ks: Int) {
        if (!player.playWhenReady) return   // pauza: nigdy nie włączaj RMF24 samo
        val kp = (ks - COFNIJ_BLOKOW).let { if (bloki.containsKey(it)) it else ks }
        val bazowy = bloki[kp] ?: bloki[ks] ?: return
        var start = bazowy.ramkaStart
        for (kk in kp..ks) {
            val b = bloki[kk] ?: continue
            val tp = b.pierwMowaS ?: continue
            start = b.ramkaStart + ((tp - UstMowy.margPocz(this)) * sr()).toLong()
            LogMowy.dodaj(String.format(Locale.US, "Początek mowy w bloku %+d: %.1f s", kk - ks, tp))
            break
        }
        trybRmf = true
        Statystyki.rmf(this)
        powrotUstawiony = false
        LogMowy.graRmf.value = true
        odswiezOpis()
        rmf.start(start)
        LogMowy.dodaj(String.format(Locale.US, "→ RMF24 (opóźnienie %.0f s)", rmf.opoznienieS()))
        if (trybSpotify) { spotifyGralo = false; naSpotify { it.playerApi.pause() } }
        glosnoscGlowna = if (trybSpotify) 0f else player.volume
        przejscie { t ->
            rmf.ustawGlosnosc(t)
            if (!trybSpotify) player.volume = glosnoscGlowna * (1 - t)
        }
    }

    private fun ustawPowrot(ks: Int) {
        val b = bloki[ks] ?: return
        val ost = b.ostMowaS
        val pop = bloki[ks - 1]
        val MARGINES_S = UstMowy.margKon(this)
        val koniec: Float = when {
            ost != null -> minOf(KONIEC_MOWY_S, ost + MARGINES_S)
            pop?.ostMowaS != null ->
                ((pop.ramkaStart - b.ramkaStart) / sr().toFloat()) + pop.ostMowaS + MARGINES_S
            else -> KONIEC_MOWY_S
        }
        val cel = b.ramkaStart + (koniec * sr()).toLong()
        powrotUstawiony = true
        LogMowy.dodaj(String.format(Locale.US, "Koniec mowy: powrót %+.1f s od początku bloku muzyki", koniec))
        if (rmf.pozycja >= cel) wrocZRmf() else rmf.cel = cel
    }

    private fun wrocZRmf() {
        if (!trybRmf) return
        trybRmf = false
        LogMowy.dodaj("← powrót do radia głównego")
        odswiezOpis()
        if (trybSpotify) {
            spotifyKomendaMs = System.currentTimeMillis(); spotifyPonowienia = 0; naSpotify { it.playerApi.resume() }
            if (getSharedPreferences("ustawienia", MODE_PRIVATE).getBoolean("ekran_aa", true)) {
                handler.removeCallbacks(wrocEkranAA)
                handler.postDelayed(wrocEkranAA, 3000)
            }
        }
        przejscie(koniec = { rmf.stop(); LogMowy.graRmf.value = false }) { t ->
            rmf.ustawGlosnosc(1 - t)
            if (!trybSpotify) player.volume = t
        }
    }

    /** Przerywa RMF24 bez przejścia (pauza, stop, zmiana stacji). */
    private fun przerwijRmf() {
        handler.removeCallbacks(krokPrzejscia)
        zwolnijWygaszany()
        rmf.stop()
        // Spotify NIE jest tu wznawiane: przy pauzie (np. rozłączenie Bluetooth) ma zostać
        // zatrzymane, a przy zmianie stacji/wznowieniu zajmuje się nim graj() i obsługa pauzy
        val byl = trybRmf
        trybRmf = false
        LogMowy.graRmf.value = false
        if (!trybSpotify) player.volume = 1f
        if (byl) odswiezOpis()
    }

    private var krokPrzejscia = Runnable {}
    /** Stary odtwarzacz z przenikania; musi zostać zwolniony, nawet gdy przejście przerwano. */
    private var wygaszany: ExoPlayer? = null
    private fun zwolnijWygaszany() {
        wygaszany?.let { it.release(); LogMowy.dodaj("Przenikanie przerwane, stary odtwarzacz zatrzymany") }
        wygaszany = null
    }

    private fun przejscie(koniec: () -> Unit = {}, krok: (Float) -> Unit) {
        handler.removeCallbacks(krokPrzejscia)
        zwolnijWygaszany()
        val kroki = 20
        var i = 0
        krokPrzejscia = object : Runnable {
            override fun run() {
                i++
                krok(i / kroki.toFloat())
                if (i < kroki) handler.postDelayed(this, (UstMowy.czasPrzejscia(this@RadioService) * 1000 / kroki).toLong()) else koniec()
            }
        }
        handler.post(krokPrzejscia)
    }

    // Fokus dźwięku obsługujemy sami: powiadomienia i inne aplikacje nie zatrzymują radia,
    // pauza tylko na czas rozmowy telefonicznej.
    private val am by lazy { getSystemService(AudioManager::class.java) }
    private var pauzaRozmowa = false
    private fun rozmowa() = am.mode == AudioManager.MODE_IN_CALL ||
        am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_RINGTONE
    private val zadanieFokusu by lazy {
        android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ z ->
                when (z) {
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                        if (rozmowa() && player.playWhenReady) {
                            pauzaRozmowa = true
                            rozmowaWAucie = bylePolaczenieAuta != androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED
                            LogMowy.dodaj("Rozmowa telefoniczna: pauza")
                            player.pause()
                        } else LogMowy.dodaj("Inna aplikacja użyła dźwięku, gram dalej")
                    AudioManager.AUDIOFOCUS_GAIN -> if (pauzaRozmowa) {
                        pauzaRozmowa = false
                        poRozmowie()
                    }
                }
            }, handler)
            .build()
    }
    /** Rozmowa telefoniczna (co 5 s): przy Spotify aplikacja nie ma fokusu dźwięku, więc sama nie dostaje
     *  sygnału o rozmowie. Przerywamy RMF24 i radio, po rozmowie wznawiamy. */
    private var rmfPrzezRozmowe = false
    private var rozmowaWAucie = false
    private fun pilnujRozmowy() {
        if (rozmowa()) {
            if (trybRmf) {
                LogMowy.dodaj("Rozmowa telefoniczna: przerywam RMF24")
                przerwijRmf()
                rmfPrzezRozmowe = true
            }
            if (!trybSpotify && player.playWhenReady) {
                pauzaRozmowa = true
                rozmowaWAucie = bylePolaczenieAuta != androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED
                LogMowy.dodaj("Rozmowa telefoniczna: pauza")
                player.pause()
            }
        } else {
            if (rmfPrzezRozmowe) {
                rmfPrzezRozmowe = false
                val wAucie = bylePolaczenieAuta != androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED
                handler.postDelayed({
                    if (wAucie && bylePolaczenieAuta == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED)
                        LogMowy.dodaj("Koniec rozmowy, ale auto rozłączone: nie wznawiam Spotify")
                    else if (trybSpotify && player.playWhenReady) {
                        LogMowy.dodaj("Koniec rozmowy: wznawiam Spotify")
                        spotifyKomendaMs = System.currentTimeMillis(); spotifyPonowienia = 0
                        naSpotify { it.playerApi.resume() }
                    }
                }, 3000)
            }
            if (pauzaRozmowa) {
                pauzaRozmowa = false
                poRozmowie()
            }
        }
    }

    private fun poRozmowie() {
                // rozmowa w aucie zakończona wyłączeniem auta: koniec rozmowy i rozłączenie Android Auto
                // przychodzą prawie razem – czekamy 3 s i nie wznawiamy, jeśli auto się rozłączyło
                handler.postDelayed({
                    if (rozmowaWAucie && bylePolaczenieAuta == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED) {
                        LogMowy.dodaj("Koniec rozmowy, ale auto rozłączone: nie wznawiam")
                        getSharedPreferences("ustawienia", MODE_PRIVATE).edit().putBoolean("pauza_auta", true).apply()
                    } else if (!player.playWhenReady && player.mediaItemCount > 0) {
                        LogMowy.dodaj("Koniec rozmowy: wznawiam")
                        player.play()
                    }
                }, 3000)
    }

    private fun wezFokus() { if (!trybSpotify) am.requestAudioFocus(zadanieFokusu) }
    private fun oddajFokus() { am.abandonAudioFocusRequest(zadanieFokusu) }

    /** Dla sesji: radio na żywo, bez znanego czasu trwania (pasek --:-- także przy Spotify). */
    private fun owijka(p: ExoPlayer) = object : ForwardingPlayer(p) {
        override fun getDuration() = C.TIME_UNSET
        override fun getContentDuration() = C.TIME_UNSET
        override fun isCurrentMediaItemSeekable() = false
        override fun isCurrentMediaItemLive() = true
    }

    // Bufor jak w skrypcie (mpv cache-pause-wait=10): start od razu, ale po
    // pierwszym przerwaniu radio czeka na 10 s zapasu, żeby kolejne krótkie
    // problemy z siecią nie przerywały grania. Pobieranie ponawiane po cichu.
    private fun nowyPlayer(fokus: Boolean): ExoPlayer {
      val w = Wyrownywacz()
      val sink = androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(this)
          .setAudioProcessors(arrayOf(ProcesorGlosnosci(w))).build()
      // tor dźwięku z wyrównywaniem głośności (etap 4) + metadane ICY (tytuły)
      val renderery = androidx.media3.exoplayer.RenderersFactory { h, _, audio, _, meta ->
          arrayOf(
              androidx.media3.exoplayer.audio.MediaCodecAudioRenderer(this,
                  androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT, h, audio, sink),
              androidx.media3.exoplayer.metadata.MetadataRenderer(meta, h.looper)
          )
      }
      return ExoPlayer.Builder(this, renderery)
        .setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 60_000, 1_500, 10_000)
            .build())
        // Disco Radio i Eska 2 przedstawiają się jak Python (jak RMF24): tak serwery nie wstawiają
        // reklam; pozostałe stacje zwykle. DefaultDataSource obsługuje też plik ciszy (Spotify).
        .setMediaSourceFactory(DefaultMediaSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(this,
                androidx.media3.datasource.ResolvingDataSource.Factory(
                    androidx.media3.datasource.DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
                ) { spec ->
                    val host = spec.uri.host ?: ""
                    if (HOSTY_JAK_PYTHON.any { host.endsWith(it) })
                        spec.withAdditionalHeaders(mapOf("User-Agent" to UA_PYTHON)) else spec
                }))
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                override fun getMinimumLoadableRetryCount(dataType: Int) = 8
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo) =
                    minOf(info.errorCount * 1000L, 3000L)
            }))
        .setAudioAttributes(atrybuty, false)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build().also { wyrownywacze[it] = w }
    }

    // ---------- Głośność (etap 4) ----------
    private val wyrownywacze = java.util.WeakHashMap<ExoPlayer, Wyrownywacz>()
    /** Ostatnie wzmocnienie każdej stacji: powrót do stacji startuje blisko właściwego poziomu. */
    private val pamiecGlosnosci = HashMap<String, Float>()
    private var zalogowanoGlosnosc = false
    private var startGlosnosciMs = 0L

    private fun ustawWyrownywacz(w: Wyrownywacz, id: String) {
        w.wlaczone = UstGlosnosci.wlaczone(this)
        w.cel = UstGlosnosci.cel(this)
        w.maks = UstGlosnosci.maks(this)
        w.korekta = UstGlosnosci.korekta(this, id)
    }

    /** Nowa stacja w odtwarzaczu p: pomiar od zera. */
    private fun opisRmf(): String {
        val r = rmf.wyr
        val pr = if (r.poziom.isNaN()) "mierzę…" else String.format(Locale.US, "%.1f LUFS", r.poziom)
        return "RMF24: poziom $pr, wzmocnienie " + String.format(Locale.US, "%+.1f dB", r.wzmocnienie)
    }

    private fun startGlosnosci(p: ExoPlayer, s: Stacja?) {
        val w = wyrownywacze[p] ?: return
        val id = s?.id ?: return
        ustawWyrownywacz(w, id)
        w.reset(pamiecGlosnosci[id] ?: w.korekta)
        zalogowanoGlosnosc = false
        startGlosnosciMs = System.currentTimeMillis()
    }

    /** Co tik: ustawienia z zakładki Głośność, podgląd, jednorazowy wpis w logu. */
    private fun odswiezGlosnosc() {
        val s = obecna
        rmf.wyr.also { ustawWyrownywacz(it, UstGlosnosci.ID_RMF) }
        val dopiszRmf = { o: String -> if (trybRmf) o + "\n" + opisRmf() else o }
        if (s == null || trybSpotify) {
            StanGlosnosci.opis.value = dopiszRmf(
                if (trybSpotify) "Spotify: wyrównuje samo Spotify (Normalizuj głośność)" else "—")
            return
        }
        val w = wyrownywacze[player] ?: return
        ustawWyrownywacz(w, s.id)
        val fmt = { v: Float -> String.format(Locale.US, "%+.1f dB", v) }
        val poziom = if (w.poziom.isNaN()) "mierzę…" else String.format(Locale.US, "%.1f LUFS", w.poziom)
        if (!w.poziom.isNaN()) pamiecGlosnosci[s.id] = w.wzmocnienie
        StanGlosnosci.opis.value = dopiszRmf("${s.nazwa}: poziom $poziom, wzmocnienie ${fmt(w.wzmocnienie)}")
    }

    private val sluchacz = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            LogMowy.dodaj("Błąd strumienia: ${error.errorCodeName}")
            wznow()
        }
        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)
                LogMowy.dodaj("Wstrzymane przez system (powód $reason, np. fokus dźwięku)")
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) { proby = 0; probyZSiecia = 0 }
        }
        override fun onMetadata(metadata: Metadata) {
            for (i in 0 until metadata.length()) {
                val e = metadata.get(i)
                if (e is IcyInfo && e.title != null && e.title != icyTytul) {
                    icyTytul = e.title!!
                    okladka = null
                    odswiezOpis()
                    szukajOkladki(icyTytul)
                }
            }
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (cichaZmiana) return  // niesłyszalne „pauza → gra” dla ekranu Android Auto
            val powod = when (reason) {
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "przycisk"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "inna aplikacja przejęła dźwięk"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "odłączone słuchawki"
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "sterowanie zdalne"
                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "koniec strumienia"
                else -> "powód $reason"
            }
            LogMowy.dodaj((if (playWhenReady) "Gra" else "PAUZA") + ": $powod")
            if (playWhenReady) getSharedPreferences("ustawienia", MODE_PRIVATE).edit().putBoolean("pauza_auta", false).apply()
            handler.removeCallbacks(probaWznowienia)
            if (!playWhenReady && StanLosowania.losujeTeraz(this@RadioService)) Synchro.wyslijAuto()
            if (!playWhenReady) {
                // pauza (także po odłączeniu słuchawek): bez RMF24 i bez nasłuchu
                przerwijRmf()
                nasluch.stop()
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                    probyFokus = 0
                    handler.postDelayed(probaWznowienia, 3000)
                }
            } else if (player.mediaItemCount > 0) {
                nasluchStart(); wezFokus()
                // gra „nic” (np. usługa uruchomiona od nowa przez Android Auto): po 6 s bez stacji losujemy
                handler.removeCallbacks(bezStacji)
                handler.postDelayed(bezStacji, 6000)
            }
            // Spotify było stacją, ale po długiej pauzie tryb Spotify się zakończył (odtwarzacz przeszedł w spoczynek):
            // uruchamiamy stację od nowa, zamiast grać ciszę
            val o = obecna
            if (playWhenReady && !trybSpotify && o != null && o.adres == SPOTIFY_ADRES) {
                LogMowy.dodaj("Spotify po długiej pauzie: uruchamiam ponownie")
                handler.post { if (player.playWhenReady) graj(o) }
                return
            }
            if (!trybSpotify) return
            if (playWhenReady) { spotifyGralo = false; wznowSpotify() }
            else naSpotify { it.playerApi.pause(); LogMowy.dodaj("Spotify: pauza") }
        }
        override fun onPlaybackStateChanged(state: Int) {
            // log zacięć radia głównego (po tym, jak już grało)
            if (state == Player.STATE_BUFFERING && grałoOk && player.playWhenReady && !trybSpotify) {
                zacieOd = System.currentTimeMillis()
                LogMowy.dodaj("Radio główne: zacięcie sieci, buforuję (czekam na 10 s zapasu)")
            }
            if (state == Player.STATE_READY && zacieOd > 0) {
                LogMowy.dodaj(String.format(Locale.US, "Radio główne: gra dalej po %.0f s",
                    (System.currentTimeMillis() - zacieOd) / 1000.0))
                zacieOd = 0L
            }
            if (state == Player.STATE_READY) grałoOk = true
            if (state == Player.STATE_IDLE) { grałoOk = false; zacieOd = 0L }
            if (state == Player.STATE_IDLE) { przerwijRmf(); nasluch.stop(); if (!pauzaRozmowa) oddajFokus() }
            if (state == Player.STATE_IDLE && trybSpotify) { LogMowy.dodaj("Spotify: odtwarzacz w spoczynku, koniec trybu Spotify"); zakonczSpotify() }
        }
    }

    private var grałoOk = false
    private var zacieOd = 0L
    private var ostCiecie = ""
    private var ostMowaLog = ""

    /** Po przejęciu dźwięku przez inną aplikację (np. dźwięk powiadomienia) wznawia, gdy ona skończy. */
    private var probyFokus = 0
    private val probaWznowienia = object : Runnable {
        override fun run() {
            if (player.playWhenReady || player.mediaItemCount == 0) return
            val am = getSystemService(AudioManager::class.java)
            val rozmowa = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
                || am.mode == AudioManager.MODE_RINGTONE
            if (!rozmowa && !am.isMusicActive) {
                LogMowy.dodaj("Inna aplikacja skończyła, wznawiam radio")
                player.play()
            } else if (++probyFokus < 24) handler.postDelayed(this, 5000)
            else LogMowy.dodaj("Dźwięk zajęty dłużej niż 2 min, zostaje pauza")
        }
    }

    override fun onCreate() {
        super.onCreate()
        LogMowy.init(this)
        LogMowy.dodaj("Usługa radia: start")
        zglosPoprzednieZamkniecie()
        WifiAuta.zarejestruj(this)
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java).registerNetworkCallback(
                android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), diagWifi, handler)
        }
        Synchro.start(this)
        player = nowyPlayer(true)
        player.addListener(sluchacz)
        val stop = CommandButton.Builder()
            .setDisplayName("Stop")
            .setIconResId(R.drawable.ic_stop)
            .setSessionCommand(SessionCommand(KOMENDA_STOP, Bundle.EMPTY))
            .build()
        sesja = MediaLibrarySession.Builder(this, owijka(player), Komendy())
            .setCustomLayout(ImmutableList.of(stop))
            .build()
        handler.postDelayed(tik, TIK_S * 1000L)
        runCatching { getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(siec) }
        runCatching { auto.type.observeForever(obserwatorAuta) }
        runCatching { getSystemService(AudioManager::class.java).registerAudioDeviceCallback(urzadzenia, handler) }
    }

    // ---------- Sesja: aplikacja, powiadomienie, Android Auto ----------

    private fun elementBiblioteki(id: String, tytul: String, podtytul: String?) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(tytul).setSubtitle(podtytul).setArtist(podtytul)
                .apply { if (id != ID_LOSUJ) setArtworkData(Okladki.logo(tytul, 128), MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                .setIsBrowsable(false).setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build()
        ).build()

    private fun listaAuta(): List<MediaItem> {
        val m = Magazyn(this)
        val tryb = if (StanLosowania.trybAuto(this)) "tryb auto" else "stacja dnia"
        return listOf(elementBiblioteki(ID_LOSUJ, "🎲 Graj losowo", tryb)) +
            m.stacje.map { elementBiblioteki(it.id, it.nazwa, if (m.wLosowaniu(it.id)) "w losowaniu" else null) }
    }

    /** Zastępczy element (cisza), dopóki właściwa stacja się nie uruchomi. */
    private fun zastepczy(id: String) = MediaItem.Builder()
        .setUri(Uri.fromFile(plikCiszy(this))).setMediaId(id).build()

    private inner class Komendy : MediaLibrarySession.Callback {
        override fun onConnect(
            session: MediaSession, controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val k = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(KOMENDA_GRAJ, Bundle.EMPTY))
                .add(SessionCommand(KOMENDA_LOSUJ, Bundle.EMPTY))
                .add(SessionCommand(KOMENDA_STOP, Bundle.EMPTY))
                .build()
            // radio na żywo: bez przewijania (znika pasek czasu --:--) i bez poprzedni/następny
            val p = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .removeAll(
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                ).build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(k).setAvailablePlayerCommands(p).build()
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand, args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                KOMENDA_GRAJ -> {
                    prefs.edit().putBoolean("aktywne", false).apply()
                    Magazyn(this@RadioService).stacja(args.getString("id") ?: "")?.let { graj(it) }
                }
                KOMENDA_LOSUJ -> losujZeSchowkiem()
                KOMENDA_STOP -> { player.stop(); player.clearMediaItems(); obecna = null }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
            params: MediaLibraryService.LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val korzen = MediaItem.Builder().setMediaId(ID_KORZEN).setMediaMetadata(
                MediaMetadata.Builder().setTitle("Radio").setIsBrowsable(true).setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS).build()
            ).build()
            return Futures.immediateFuture(LibraryResult.ofItem(korzen, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val lista = if (parentId == ID_KORZEN) listaAuta() else emptyList()
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(lista), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val e = listaAuta().firstOrNull { it.mediaId == mediaId }
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItem(e, null))
        }

        /** Wybór w Android Auto: uruchamiamy stację po swojemu, a sesji oddajemy element zastępczy. */
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val id = mediaItems.firstOrNull()?.mediaId ?: ID_LOSUJ
            handler.post { uruchomZBiblioteki(id) }
            return Futures.immediateFuture(MediaItemsWithStartPosition(listOf(zastepczy(id)), 0, C.TIME_UNSET))
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaItemsWithStartPosition> {
            LogMowy.dodaj("Wznowienie z zewnątrz (${controller.packageName})")
            handler.post { uruchomZBiblioteki(ID_LOSUJ) }
            return Futures.immediateFuture(MediaItemsWithStartPosition(listOf(zastepczy(ID_LOSUJ)), 0, C.TIME_UNSET))
        }
    }

    private fun uruchomZBiblioteki(id: String) {
        if (id == ID_LOSUJ) { losujZeSchowkiem(); return }
        prefs.edit().putBoolean("aktywne", false).apply()
        Magazyn(this).stacja(id)?.let { graj(it) } ?: losuj()
    }

    // ---------- Losowanie ----------

    private fun wylosuj(m: Magazyn, bez: String?): Stacja? {
        val pula = m.losowanie.filter { it.id != bez && m.stacja(it.id) != null }
            .ifEmpty { m.losowanie.filter { m.stacja(it.id) != null } }
        val suma = pula.sumOf { it.waga }
        if (suma <= 0) return null
        var r = los.nextDouble() * suma
        for (l in pula) {
            r -= l.waga
            if (r < 0) return m.stacja(l.id)
        }
        return m.stacja(pula.last().id)
    }

    /** Numer losowania: rośnie przy każdym nowym wylosowaniu stacji. */
    private fun nrLosu() = prefs.getInt("los_nr", 0)

    /** Tryb auto: najpierw stan auto z drugiego urządzenia (strona), potem losowanie. */
    private fun losujZeSchowkiem() = Synchro.pobierzAuto { losuj() }

    private fun losuj() {
        val m = Magazyn(this)
        val e = prefs.edit().putBoolean("aktywne", true)
        val s: Stacja? = if (StanLosowania.trybAuto(this)) {
            val id = prefs.getString("auto_id", null)
            val biezaca = id?.takeIf { m.wLosowaniu(it) }?.let { m.stacja(it) }
            if (biezaca != null && StanLosowania.autoSek(this) < StanLosowania.autoMin(this) * 60) biezaca
            else wylosuj(m, id)?.also { Statystyki.losowanie(this, it.nazwa); e.putString("auto_id", it.id).putInt("auto_sek", 0).putInt("los_nr", nrLosu() + 1) }
        } else {
            val dzis = LocalDate.now().toString()
            val id = prefs.getString("dzien_id", null)
            val biezaca = id?.takeIf { prefs.getString("dzien_data", "") == dzis && m.wLosowaniu(it) }
                ?.let { m.stacja(it) }
            biezaca ?: wylosuj(m, null)?.also {
                Statystyki.losowanie(this, it.nazwa)
                e.putString("dzien_data", dzis).putString("dzien_id", it.id).putInt("los_nr", nrLosu() + 1)
            }
        }
        e.apply()
        s?.let { graj(it) }
        if (StanLosowania.trybAuto(this)) Synchro.wyslijAuto()
    }

    /** Co 5 s: w trybie auto liczy czas słuchania i po godzinie zmienia stację. */
    private val tik = object : Runnable {
        override fun run() {
            handler.postDelayed(this, TIK_S * 1000L)
            pilnujRozmowy()
            sprawdzZawieszenie()
            odswiezGlosnosc()
            // statystyki: czas grania stacji (RMF24 w czasie mowy osobno, Spotify tylko gdy faktycznie gra)
            obecna?.let { s ->
                if (player.isPlaying && !(trybSpotify && spotifyPauza && !trybRmf))
                    Statystyki.czas(this@RadioService, if (trybRmf) Statystyki.RMF else s.nazwa, TIK_S.toLong())
            }
            // nasłuch RMF24 bez nowego bloku przez 60 s (np. zawieszony po utracie sieci): restart
            if (nasluch.dziala && player.isPlaying &&
                System.currentTimeMillis() - nasluch.ostatniBlokMs > 60_000) {
                LogMowy.dodaj("Nasłuch RMF24 zawieszony od 60 s, uruchamiam ponownie")
                przerwijRmf()
                nasluch.stop()
                nasluchStart()
            }
            // jak w skrypcie: o x:28 i x:58 (przed wiadomościami) świeży nasłuch RMF24
            val kal = java.util.Calendar.getInstance()
            val min = kal.get(java.util.Calendar.MINUTE)
            val klucz = "${kal.get(java.util.Calendar.DAY_OF_YEAR)}-${kal.get(java.util.Calendar.HOUR_OF_DAY)}-$min"
            // jak w skrypcie: gdy trwa mowa (RMF24 gra albo nasłuch właśnie słyszy mowę), bez restartu
            val ostBlok = bloki.keys.maxOrNull()?.let { bloki[it] }
            val trwaMowa = trybRmf || ostatniWerdykt == "MOWA" || ostBlok?.jestMowa == true
            if ((min == 28 || min == 58) && ostCiecie != klucz && nasluch.dziala && player.isPlaying && trwaMowa &&
                ostMowaLog != klucz) {
                ostMowaLog = klucz
                LogMowy.dodaj(String.format(Locale.US, "x:%02d – trwa mowa, nasłuch bez restartu", min))
            }
            if ((min == 28 || min == 58) && ostCiecie != klucz && nasluch.dziala && !trwaMowa && player.isPlaying) {
                ostCiecie = klucz
                LogMowy.dodaj(String.format(Locale.US, "Godzina x:%02d – nowy nasłuch RMF24", min))
                nasluch.stop()
                nasluchStart()
            }
            if (!StanLosowania.losujeTeraz(this@RadioService) ||
                !StanLosowania.trybAuto(this@RadioService) || !player.isPlaying) return
            // czas względny: minuty, gdy gra RMF24, się nie liczą
            if (trybRmf && StanLosowania.wzgledny(this@RadioService)) return
            // RMF24 (etap 3): w czasie względnym minuty RMF24 nie będą się liczyć
            val sek = StanLosowania.autoSek(this@RadioService) + TIK_S
            if (sek >= StanLosowania.autoMin(this@RadioService) * 60) {
                val m = Magazyn(this@RadioService)
                val nowa = wylosuj(m, prefs.getString("auto_id", null))
                prefs.edit().putInt("auto_sek", 0).putString("auto_id", nowa?.id).putInt("los_nr", nrLosu() + 1).apply()
                LogMowy.dodaj("Auto: minął czas, zmiana stacji na ${nowa?.nazwa ?: "(brak)"}")
                nowa?.let { Statystyki.losowanie(this@RadioService, it.nazwa) }
                nowa?.let { graj(it) }
                Synchro.wyslijAuto()
            } else {
                val e = prefs.edit().putInt("auto_sek", sek)
                val teraz = System.currentTimeMillis()
                if (teraz - ostatniZapis > 30_000) { e.commit(); ostatniZapis = teraz } else e.apply()
                if (sek % 60 < TIK_S) odswiezOpis()
                if (sek % 300 < TIK_S) Synchro.wyslijAuto()
            }
        }
    }

    // ---------- Opis w powiadomieniu ----------

    /** Tytuł utworu ze strumienia (ICY). */
    private var icyTytul = ""

    /** Wiersz 1: stacja (+ licznik trybu auto), wiersz 2: co gra teraz. */
    private fun opis(s: Stacja): MediaMetadata {
        val auto = StanLosowania.losujeTeraz(this) && StanLosowania.trybAuto(this)
        val wiersz1 = if (auto) "${s.nazwa} · ${StanLosowania.autoSek(this) / 60}/" +
            "${StanLosowania.autoMin(this)} min" else s.nazwa
        val wiersz2 = when {
            trybRmf -> "Teraz gra RMF24"
            trybSpotify -> spotifyUtwor
            else -> icyTytul
        }.ifEmpty { null }
        val obraz = if (trybRmf) Okladki.logo("RMF24") else okladka ?: Okladki.logo(s.nazwa)
        return MediaMetadata.Builder().setStation(s.nazwa).setTitle(wiersz1).setArtist(wiersz2)
            .setArtworkData(obraz, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build()
    }

    private val watekOkladek = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun szukajOkladki(tytul: String) {
        watekOkladek.execute {
            val o = Okladki.szukaj(tytul) ?: return@execute
            handler.post {
                if (tytul == icyTytul && !trybSpotify) { okladka = o; odswiezOpis() }
            }
        }
    }

    private fun odswiezOpis() {
        val s = obecna ?: return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != s.id) return
        val nowy = opis(s)
        val stary = item.mediaMetadata
        if (stary.artist == nowy.artist && stary.title == nowy.title &&
            stary.artworkData.contentEquals(nowy.artworkData)) return
        // ten sam adres: odtwarzanie trwa, zmienia się tylko opis
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(nowy).build())
    }

    // ---------- Odtwarzanie ----------

    private fun graj(s: Stacja) {
        LogMowy.dodaj("Start stacji: ${s.nazwa}")
        przerwijRmf()
        anulujPrzenikanie()
        val poprzednia = obecna
        obecna = s
        icyTytul = ""
        okladka = null
        val nr = ++numerGraj
        val gralRadio = !trybSpotify && player.isPlaying && player.volume > 0f
        if (s.adres == SPOTIFY_ADRES) {
            // radio → Spotify: najpierw ściszenie radia
            if (gralRadio) {
                val g = player.volume
                przejscie(koniec = { if (nr == numerGraj) grajSpotify(s) }) { t -> player.volume = g * (1 - t) }
            } else grajSpotify(s)
            return
        }
        val bylSpotify = trybSpotify
        if (trybSpotify) zakonczSpotify()
        val klucz = getSharedPreferences("ustawienia", MODE_PRIVATE).getString("klucz_di", "") ?: ""
        val item = MediaItem.Builder()
            .setUri(s.adres.replace(ZNACZNIK_DI, klucz.trim()))
            .setMediaId(s.id)
            .setMediaMetadata(opis(s))
            .build()
        proby = 0; probyZSiecia = 0
        handler.removeCallbacks(ponow)
        // przenikanie: tylko radio → radio, gdy coś gra; DI.FM → DI.FM nie (jeden strumień naraz)
        val diFm = { a: String? -> a?.contains("di.fm") == true }
        val moznaPrzenikac = !bylSpotify && player.isPlaying && poprzednia != null &&
            !(diFm(poprzednia.adres) && diFm(s.adres))
        if (moznaPrzenikac) { przenikaj(item); return }
        // bez przenikania (DI.FM → DI.FM, Spotify → radio): ściszenie, przełączenie, pogłośnienie
        if (gralRadio) {
            val g = player.volume
            przejscie(koniec = { if (nr == numerGraj) startZPoglosnieniem(item, nr) }) { t -> player.volume = g * (1 - t) }
        } else startZPoglosnieniem(item, nr)
    }

    private var numerGraj = 0

    private fun startZPoglosnieniem(item: MediaItem, nr: Int) {
        player.setAudioAttributes(atrybuty, false)
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_OFF
        startGlosnosci(player, obecna)
        val p = player
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) return
                p.removeListener(this)
                if (nr != numerGraj || p !== player) return
                przejscie { t -> if (nr == numerGraj && p === player) p.volume = t }
            }
        })
        player.setMediaItem(item)
        player.prepare()
        player.play()
        wezFokus()
        nasluchStart()
    }

    private val przekroczenie = Runnable {
        val n = oczekujacy ?: return@Runnable
        LogMowy.dodaj("Nowa stacja nie ruszyła w 15 s, przełączam bez przenikania")
        val item = n.currentMediaItem
        anulujPrzenikanie()
        startGlosnosci(player, obecna)
        item?.let { player.setMediaItem(it); player.prepare(); player.play() }
    }

    private fun anulujPrzenikanie() {
        handler.removeCallbacks(przekroczenie)
        oczekujacy?.release()
        oczekujacy = null
    }

    /** Nowa stacja startuje po cichu w drugim odtwarzaczu; gdy gra, następuje przenikanie. */
    private fun przenikaj(item: MediaItem) {
        val nowy = nowyPlayer(false)
        oczekujacy = nowy
        startGlosnosci(nowy, obecna)
        nowy.volume = 0f
        nowy.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying || oczekujacy !== nowy) return
                nowy.removeListener(this)
                zamien(nowy)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (oczekujacy !== nowy) return
                nowy.removeListener(this)
                LogMowy.dodaj("Nowa stacja: błąd ${error.errorCodeName}, przełączam bez przenikania")
                handler.removeCallbacks(przekroczenie)
                oczekujacy = null
                nowy.release()
                startGlosnosci(player, obecna)
                player.setMediaItem(item); player.prepare(); player.play()
            }
        })
        nowy.setMediaItem(item)
        nowy.prepare()
        nowy.play()
        handler.postDelayed(przekroczenie, 15_000)
    }

    private fun zamien(nowy: ExoPlayer) {
        handler.removeCallbacks(przekroczenie)
        oczekujacy = null
        val stary = player
        stary.removeListener(sluchacz)
        player = nowy
        nowy.addListener(sluchacz)
        sesja?.player = owijka(nowy)
        LogMowy.dodaj("Przenikanie stacji")
        val g = stary.volume
        przejscie(koniec = {
            wygaszany = null
            stary.release()
            nowy.setAudioAttributes(atrybuty, false)
        }) { t ->
            stary.volume = g * (1 - t)
            nowy.volume = t
        }
        wygaszany = stary   // po przejscie(), które zwalnia poprzedni wygaszany
        nasluchStart()
    }

    private val ponow = Runnable {
        if (player.mediaItemCount > 0 && !trybSpotify) {
            LogMowy.dodaj("Ponowne łączenie ze stacją")
            player.prepare(); player.play()
            wezFokus()
            nasluchStart()   // nasłuch RMF24 zatrzymał się przy błędzie strumienia
        }
    }

    // ---------- Spotify ----------

    private fun elementSpotify(s: Stacja, tytul: String): MediaItem {
        spotifyUtwor = tytul
        return MediaItem.Builder()
            .setUri(Uri.fromFile(plikCiszy(this)))
            .setMediaId(s.id)
            .setMediaMetadata(opis(s))
            .build()
    }

    private val bezStacji = Runnable {
        if (obecna == null && !trybSpotify && player.playWhenReady) {
            LogMowy.dodaj("Gra bez stacji (wznowienie z zewnątrz), losuję")
            losujZeSchowkiem()
        }
    }

    /** Wznowienie Spotify ze sprawdzeniem: po powrocie do auta Spotify bywa uruchomione od nowa,
     *  a stare połączenie App Remote martwe (polecenia giną bez odpowiedzi).
     *  Gdy po 5 s Spotify nie zgłosi grania: nowe połączenie i „wznów”; po kolejnych 7 s playlista od nowa. */
    private fun wznowSpotify(proba: Int = 0) {
        val pl = SpotifyUst.wybrana(this) ?: return
        LogMowy.dodaj(if (proba == 0) "Spotify: wznów" else "Spotify nie ruszyło, łączę od nowa i wznawiam")
        spotifyKomendaMs = System.currentTimeMillis(); if (proba == 0) spotifyPonowienia = 0
        spotifyGralo = false
        if (proba > 0) { spotify?.let { runCatching { SpotifyAppRemote.disconnect(it) } }; spotify = null }
        naSpotify { r ->
            r.playerApi.resume().setErrorCallback { if (trybSpotify) startSpotify(pl.uri, pl.utwory) }
        }
        handler.postDelayed({
            if (!trybSpotify || trybRmf || !player.playWhenReady || spotifyGralo) return@postDelayed
            if (proba == 0) wznowSpotify(1)
            else {
                LogMowy.dodaj("Spotify nadal nie gra, uruchamiam playlistę od nowa")
                spotify?.let { runCatching { SpotifyAppRemote.disconnect(it) } }; spotify = null
                startSpotify(pl.uri, pl.utwory)
            }
        }, if (proba == 0) 5000L else 7000L)
    }

    private fun grajSpotify(s: Stacja) {
        val pl = SpotifyUst.wybrana(this)
        if (pl == null) {
            LogMowy.dodaj("Spotify: nie wybrano playlisty")
            return
        }
        handler.removeCallbacks(ponow)
        oddajFokus()     // fokus potrzebny aplikacji Spotify
        trybSpotify = true
        spotifyGralo = false
        spotifyUtwor = ""
        // cisza w pętli, bez fokusu dźwięku (inaczej Spotify by ją wyciszał i odwrotnie)
        player.setAudioAttributes(atrybuty, false)
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        spotifyUtwor = "Łączę ze Spotify..."
        player.setMediaItem(elementSpotify(s, spotifyUtwor))
        player.prepare()
        player.play()
        nasluchStart()
        // Nowe losowanie → świeży losowy start z nowym tasowaniem.
        // Pauza, stop, zamknięcie aplikacji, ręczny wybór (to samo losowanie) → powrót do ostatniego utworu,
        // o ile Spotify nadal na nim stoi (inaczej też świeży start).
        val zLosu = StanLosowania.losujeTeraz(this)
        val noweLosowanie = zLosu && prefs.getInt("spotify_los_nr", -1) != nrLosu()
        if (zLosu) prefs.edit().putInt("spotify_los_nr", nrLosu()).apply()
        val ostatni = prefs.getString("spotify_utwor_uri", null)
        if (noweLosowanie || ostatni == null) {
            if (noweLosowanie) LogMowy.dodaj("Spotify: nowe losowanie, losowy start")
            startSpotifyLosowo(pl); return
        }
        naSpotify { r ->
            r.playerApi.playerState.setResultCallback { st ->
                if (!trybSpotify) return@setResultCallback
                if (st.track != null && st.track.uri == ostatni) {
                    LogMowy.dodaj("Spotify: wracam do ostatniego utworu")
                    wznowSpotify()
                } else {
                    LogMowy.dodaj("Spotify: stoi na innym utworze, losowy start")
                    startSpotifyLosowo(pl)
                }
            }.setErrorCallback { if (trybSpotify) startSpotifyLosowo(pl) }
        }
    }

    /** Start playlisty od losowego utworu (pierwszy raz albo gdy Spotify grało coś innego). */
    private fun startSpotifyLosowo(pl: Playlista) {
        val token = SpotifyUst.token(this)
        if (token == null) startSpotify(pl.uri, pl.utwory)
        else Thread {
            val n = SpotifyUst.liczbaUtworow(token, pl.uri)
            if (n != null && n != pl.utwory) {
                SpotifyUst.zapiszLiczbe(this, n)
                LogMowy.dodaj("Spotify: playlista ma teraz $n utworów")
            }
            handler.post { if (trybSpotify) startSpotify(pl.uri, n ?: pl.utwory) }
        }.start()
    }

    /** Shuffle i start od losowego utworu; gdy indeks nie pasuje, start od początku. */
    private fun startSpotify(uri: String, utwory: Int) {
        spotifyKomendaMs = System.currentTimeMillis(); spotifyPonowienia = 0
        naSpotify { r ->
            // tasowanie wyłączone → start od losowego indeksu → tasowanie włączone ponownie:
            // Spotify układa wtedy nową kolejność (inaczej powtarza zapamiętaną kolejkę)
            r.playerApi.setShuffle(false).setResultCallback {
                val wlaczTasowanie = { handler.postDelayed({ if (trybSpotify) naSpotify { it.playerApi.setShuffle(true) } }, 1500); Unit }
                if (utwory > 1) r.playerApi.skipToIndex(uri, los.nextInt(utwory))
                    .setResultCallback { wlaczTasowanie() }
                    .setErrorCallback { r.playerApi.play(uri).setResultCallback { wlaczTasowanie() } }
                else r.playerApi.play(uri).setResultCallback { wlaczTasowanie() }
            }
        }
    }

    /** Wykonuje akcję na Spotify; gdy połączenie się zerwało, łączy ponownie. */
    private fun naSpotify(dlaKonca: Boolean = false, akcja: (SpotifyAppRemote) -> Unit) {
        spotify?.takeIf { it.isConnected }?.let { akcja(it); return }
        val params = ConnectionParams.Builder(CLIENT_ID).setRedirectUri(REDIRECT_URI)
            .showAuthView(false).build()
        SpotifyAppRemote.connect(this, params, object : Connector.ConnectionListener {
            override fun onConnected(r: SpotifyAppRemote) {
                if (dlaKonca) { akcja(r); SpotifyAppRemote.disconnect(r); return }
                if (!trybSpotify) { SpotifyAppRemote.disconnect(r); return }
                spotify?.let { SpotifyAppRemote.disconnect(it) }
                spotify = r
                akcja(r)
                r.playerApi.subscribeToPlayerState().setEventCallback { st ->
                    spotifyPauza = st.isPaused
                    // „stoi” w logu dopiero, gdy pauza trwa ponad 3 s (zmiana utworu, buforowanie
                    // i stan zaraz po połączeniu dają chwilowe „pauzy”, choć Spotify gra)
                    handler.removeCallbacks(logStoi)
                    if (st.isPaused && trybSpotify && !trybRmf && spotifyStanLog != true) handler.postDelayed(logStoi, 3000)
                    if (!st.isPaused && trybSpotify && !trybRmf && spotifyStanLog != false) {
                        spotifyStanLog = false
                        LogMowy.dodaj("Spotify: gra")
                    }
                    if (!st.isPaused) { spotifyGralo = true; handler.removeCallbacks(sprawdzPauzeSpotify) }
                    else if (trybSpotify && !trybRmf && player.playWhenReady &&
                        System.currentTimeMillis() - spotifyKomendaMs in 2_500..20_000 && spotifyPonowienia < 3 &&
                        System.currentTimeMillis() - spotifyPonowaMs > 4_000) {
                        spotifyPonowaMs = System.currentTimeMillis()
                        // zatrzymane zaraz po naszym starcie (np. Android Auto przełącza widok na Spotify): wznawiamy
                        spotifyPonowienia++
                        LogMowy.dodaj("Spotify stanęło zaraz po starcie, wznawiam ($spotifyPonowienia/3)")
                        handler.removeCallbacks(ponowSpotify)
                        handler.postDelayed(ponowSpotify, 1500)
                    }
                    else if (spotifyGralo && trybSpotify && !trybRmf && player.playWhenReady) {
                        handler.removeCallbacks(sprawdzPauzeSpotify)
                        handler.postDelayed(sprawdzPauzeSpotify, 3000)
                    }
                    val t = st.track ?: return@setEventCallback
                    if (trybSpotify && !st.isPaused && t.uri != null) prefs.edit().putString("spotify_utwor_uri", t.uri).apply()
                    val tytul = "${t.artist?.name ?: ""} – ${t.name ?: ""}"
                    if (tytul != spotifyUtwor && trybSpotify) {
                        spotifyUtwor = tytul
                        okladka = null
                        odswiezOpis()
                        t.imageUri?.let { uri ->
                            r.imagesApi.getImage(uri, com.spotify.protocol.types.Image.Dimension.LARGE)
                                .setResultCallback { bmp ->
                                    watekOkladek.execute {
                                        val png = Okladki.png(bmp)
                                        handler.post { if (spotifyUtwor == tytul && trybSpotify) { okladka = png; odswiezOpis() } }
                                    }
                                }
                        }
                    }
                }
            }

            override fun onFailure(t: Throwable) {
                // zerwanie po naszym rozłączeniu (stop, zmiana stacji) to nie błąd
                if (t.javaClass.simpleName == "SpotifyConnectionTerminatedException") {
                    if (trybSpotify && !dlaKonca) { spotify = null; LogMowy.dodaj("Spotify: połączenie zerwane, połączę przy następnej akcji") }
                    return
                }
                Log.e("Radio", "Spotify: błąd połączenia", t)
                LogMowy.dodaj("Spotify: błąd połączenia ${t.javaClass.simpleName}")
                if (trybSpotify && !dlaKonca) { spotifyUtwor = "Błąd Spotify: połącz w Ustawieniach"; odswiezOpis() }
            }
        })
    }

    private fun zakonczSpotify() {
        trybSpotify = false
        val r = spotify
        if (r != null && r.isConnected) { r.playerApi.pause(); SpotifyAppRemote.disconnect(r) }
        else naSpotify(dlaKonca = true) { it.playerApi.pause() }
        spotify = null
        player.repeatMode = Player.REPEAT_MODE_OFF
    }

    /** Nieudane próby przy działającym internecie (stacja nie odpowiada). */
    private var probyZSiecia = 0

    /** Czy telefon ma działający internet (sieć sprawdzona przez system). */
    private fun jestInternet(): Boolean = runCatching {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val k = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        k.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            k.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    /**
     * Stacja nie gra. Brak internetu: ponawiamy bez końca (2, 5, 15, 60, 120 s, potem co 2 min,
     * a po powrocie sieci od razu) i nie zmieniamy stacji. Internet jest, a stacja nie odpowiada:
     * 4 ponowne próby, przy 5. losujemy inną stację.
     */
    private fun wznow() {
        handler.removeCallbacks(ponow)
        if (!jestInternet()) {
            val s = WZNOW_ODSTEPY_S[minOf(proby, WZNOW_ODSTEPY_S.size - 1)]
            LogMowy.dodaj("Brak internetu: ponowię za $s s (bez zmiany stacji)")
            handler.postDelayed(ponow, s * 1000)
            proby++
            return
        }
        probyZSiecia++
        if (probyZSiecia >= 5) {
            probyZSiecia = 0; proby = 0
            LogMowy.dodaj("Internet jest, ale stacja ${obecna?.nazwa ?: ""} nie odpowiada: losuję inną")
            losujInna()
            return
        }
        val s = WZNOW_ODSTEPY_S[minOf(probyZSiecia - 1, WZNOW_ODSTEPY_S.size - 1)]
        LogMowy.dodaj("Stacja nie odpowiada (internet jest): próba $probyZSiecia/4 za $s s")
        handler.postDelayed(ponow, s * 1000)
    }

    /** Nowe losowanie z pominięciem stacji, która nie odpowiada (w trybie auto licznik od zera). */
    private fun losujInna() {
        val m = Magazyn(this)
        val bez = obecna?.id
        val nowa = wylosuj(m, bez) ?: return
        val e = prefs.edit().putBoolean("aktywne", true).putInt("los_nr", nrLosu() + 1)
        if (StanLosowania.trybAuto(this)) e.putString("auto_id", nowa.id).putInt("auto_sek", 0)
        else e.putString("dzien_data", LocalDate.now().toString()).putString("dzien_id", nowa.id)
        e.apply()
        Statystyki.losowanie(this, nowa.nazwa)
        graj(nowa)
        if (StanLosowania.trybAuto(this)) Synchro.wyslijAuto()
    }

    // ---------- Wyjście z auta ----------
    // Android Auto (zwłaszcza bezprzewodowe) przesyła dźwięk własnym kanałem, więc po
    // rozłączeniu Android nie zgłasza „odłączonych słuchawek” i radio grałoby z głośnika.
    /**
     * Android Auto pokazuje aplikację, której sesja ostatnio przeszła w stan „gra”. Po wiadomościach
     * wznowienie Spotify przełącza ekran na Spotify, więc nasza sesja robi niesłyszalne
     * „pauza → gra” (w trybie Spotify odtwarzacz gra tylko ciszę), żeby AA wróciło do Radia.
     */
    private var cichaZmiana = false
    private val wrocEkranAA = Runnable {
        if (!trybSpotify || trybRmf || !player.playWhenReady || player.mediaItemCount == 0 ||
            bylePolaczenieAuta == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED) return@Runnable
        cichaZmiana = true
        player.pause()
        handler.postDelayed({
            if (cichaZmiana && player.mediaItemCount > 0) player.play()
            handler.post { cichaZmiana = false }
            LogMowy.dodaj("Android Auto: wracam na ekran Radia")
        }, 500)
    }

    private val auto by lazy { androidx.car.app.connection.CarConnection(this) }
    private var bylePolaczenieAuta = androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED
    private val obserwatorAuta = androidx.lifecycle.Observer<Int> { typ ->
        val bylo = bylePolaczenieAuta
        bylePolaczenieAuta = typ
        LogMowy.dodaj("Diag: Android Auto ${nazwaAuta(bylo)} → ${nazwaAuta(typ)}, gra=${player.playWhenReady}, stacja=${obecna?.nazwa ?: "-"}")
        if (bylo == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED &&
            typ != androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED) {
            val u = getSharedPreferences("ustawienia", MODE_PRIVATE)
            LogMowy.dodaj("Diag: wznowienie AA – opcja=${u.getBoolean("wznow_auto", false)}, pauza przy wyjściu=${u.getBoolean("pauza_auta", false)}")
            // jak w skrypcie: po wejściu do auta gramy zawsze, niezależnie od tego, jak radio zostało zatrzymane
            if (u.getBoolean("wznow_auto", false)) {
                handler.postDelayed({
                    if (player.playWhenReady) { LogMowy.dodaj("Diag: po 3 s już gra, nic nie robię"); return@postDelayed }
                    LogMowy.dodaj("Połączono z Android Auto: włączam radio")
                    if (player.mediaItemCount > 0 && obecna != null) player.play() else losujZeSchowkiem()
                }, 3000)
            }
        }
        if (bylo != androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED &&
            typ == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED)
            pauzaPoWyjsciu("rozłączone Android Auto")
    }

    private fun nazwaAuta(t: Int) = when (t) {
        androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED -> "brak"
        androidx.car.app.connection.CarConnection.CONNECTION_TYPE_PROJECTION -> "połączone"
        androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NATIVE -> "natywne"
        else -> "typ $t"
    }

    /** Diagnoza: każda sieć Wi-Fi (także bez internetu) z adresem. */
    private val diagWifi = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            handler.postDelayed({
                val lp = runCatching { getSystemService(android.net.ConnectivityManager::class.java).getLinkProperties(network) }.getOrNull()
                val adr = lp?.linkAddresses?.mapNotNull { it.address.hostAddress }?.filter { !it.contains(':') }?.joinToString() ?: "?"
                LogMowy.dodaj("Diag: Wi-Fi połączone, adres $adr")
            }, 1500)
        }
        override fun onLost(network: android.net.Network) { handler.post { LogMowy.dodaj("Diag: Wi-Fi rozłączone") } }
    }

    private val zewnetrzne = setOf(
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
        android.media.AudioDeviceInfo.TYPE_BUS, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
        android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER)
    private val urzadzenia = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
            added.filter { it.isSink && it.type in zewnetrzne }.forEach {
                LogMowy.dodaj("Diag: podłączone wyjście dźwięku ${it.productName} (typ ${it.type})")
            }
        }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) {
            removed.filter { it.isSink && it.type in zewnetrzne }.forEach {
                LogMowy.dodaj("Diag: odłączone wyjście dźwięku ${it.productName} (typ ${it.type})")
            }
            if (removed.none { it.isSink && it.type in zewnetrzne }) return
            val am = getSystemService(AudioManager::class.java)
            val zostaly = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in zewnetrzne }
            if (!zostaly) pauzaPoWyjsciu("odłączone urządzenie dźwięku (" +
                removed.first { it.type in zewnetrzne }.productName + ")")
        }
    }

    private fun pauzaPoWyjsciu(powod: String) {
        if (!player.playWhenReady) return
        LogMowy.dodaj("PAUZA: $powod")
        player.pause()
        // do opcji „Wznów po połączeniu z Android Auto”
        getSharedPreferences("ustawienia", MODE_PRIVATE).edit().putBoolean("pauza_auta", true).apply()
    }

    /** Po powrocie internetu: od razu próba wznowienia, bez czekania na kolejną próbę. */
    private val siec = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            handler.post {
                if (player.playWhenReady && player.mediaItemCount > 0 && !trybSpotify &&
                    (player.playerError != null || player.playbackState == Player.STATE_IDLE)) {
                    LogMowy.dodaj("Internet wrócił, wznawiam strumień")
                    proby = 0
                    handler.removeCallbacks(ponow)
                    handler.post(ponow)
                }
            }
        }
    }

    /** Czuwanie: strumień zawieszony w buforowaniu dłużej niż 45 s jest uruchamiany od nowa. */
    private var buforOd = 0L
    private fun sprawdzZawieszenie() {
        if (trybSpotify || !player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) {
            buforOd = 0L; return
        }
        val teraz = System.currentTimeMillis()
        if (buforOd == 0L) buforOd = teraz
        else if (teraz - buforOd > 45_000) {
            buforOd = 0L
            LogMowy.dodaj("Strumień zawieszony od 45 s")
            wznow()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = sesja

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    /** Diagnoza: dlaczego system zamknął poprzedni proces aplikacji (błąd, brak pamięci, bateria…). */
    private fun zglosPoprzednieZamkniecie() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val pr = getSharedPreferences("diag", MODE_PRIVATE)
            val ost = pr.getLong("wyjscie_ms", 0L)
            val nowe = am.getHistoricalProcessExitReasons(packageName, 0, 15).filter { it.timestamp > ost }
            if (nowe.isEmpty()) return
            pr.edit().putLong("wyjscie_ms", nowe.maxOf { it.timestamp }).apply()
            val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
            nowe.sortedBy { it.timestamp }.forEach { e ->
                val powod = when (e.reason) {
                    android.app.ApplicationExitInfo.REASON_CRASH -> "błąd aplikacji"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "błąd natywny (biblioteka)"
                    android.app.ApplicationExitInfo.REASON_ANR -> "aplikacja nie odpowiadała"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "brak pamięci"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "zbyt duże zużycie zasobów"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "zamknięte przez użytkownika/system"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "wymuszone zatrzymanie"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "zabite przez system (sygnał ${e.status})"
                    android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "zakończone samo"
                    android.app.ApplicationExitInfo.REASON_FREEZER -> "zamrożone przez system"
                    android.app.ApplicationExitInfo.REASON_OTHER -> "inny powód systemu"
                    else -> "powód ${e.reason}"
                }
                val opis = e.description?.take(120)?.let { " – $it" } ?: ""
                LogMowy.dodaj("Diag: poprzednie zamknięcie ${f.format(java.util.Date(e.timestamp))}: $powod$opis")
            }
        }
    }

    override fun onDestroy() {
        if (StanLosowania.losujeTeraz(this)) Synchro.wyslijAuto()
        handler.removeCallbacksAndMessages(null)
        runCatching { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(siec) }
        runCatching { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(diagWifi) }
        LogMowy.dodaj("Usługa radia: koniec")
        runCatching { auto.type.removeObserver(obserwatorAuta) }
        runCatching { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(urzadzenia) }
        if (trybSpotify) zakonczSpotify()
        anulujPrzenikanie()
        wygaszany?.release(); wygaszany = null
        oddajFokus()
        rmf.stop()
        nasluch.zakoncz()
        sesja?.run { player.release(); release() }
        sesja = null
        super.onDestroy()
    }
}
