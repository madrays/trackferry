package com.trackferry.nativeapp.core

import com.trackferry.nativeapp.network.ClientApiService
import org.json.JSONObject
import org.junit.Test
import java.io.File
import kotlin.system.measureNanoTime

class LibraryPerfTest {
    @Test fun readMirror() {
        val dir = File(requireNotNull(System.getenv("TF_PERF_FIXTURE")))
        val result = JSONObject()
        fun time(key: String, run: () -> Unit) {
            result.put("phone.$key", measureNanoTime(run) / 1e6)
        }
        var handle = 0L
        time("open") { handle = TfCoreBridge.openMirror(File(dir, "pages.sqlite").path) }
        check(handle != 0L)
        try {
            fun data(command: String) = checkNotNull(TfCoreBridge.mirrorCall(handle, command)).get("data")
            time("page") {
                val page = data("""{"op":"page","kind":"tracks","limit":50}""") as JSONObject
                val rows = page.getJSONArray("rows")
                check(rows.length() == 50)
                repeat(rows.length()) {
                    ClientApiService.parseTrackObject(rows.getJSONObject(it), "http://127.0.0.1", "", "original")
                }
            }
            time("artist") { data("""{"op":"artist_tracks","name":"林舟0000"}""") }
            time("search") { data("""{"op":"search","query":"海","limit":200}""") }
            time("folders") { data("""{"op":"folder_tree"}""") }
        } finally {
            TfCoreBridge.closeMirror(handle)
        }
        File(dir, "phone.json").writeText(result.toString())
    }
}
