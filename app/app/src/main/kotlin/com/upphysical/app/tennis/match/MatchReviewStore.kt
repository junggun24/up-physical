package com.upphysical.app.tennis.match

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Local-only, bounded, versioned annotations. Source media is never stored here. */
internal class MatchReviewStore(private val root: File) {
    private val json=Json { encodeDefaults=true; ignoreUnknownKeys=false }
    private fun file(id: String): File {
        require(UUID.fromString(id).toString()==id) { "영상 식별자를 확인해 주세요" }
        return File(root,"$id.json")
    }

    @Synchronized fun load(id: String,sha256: String,durationMs: Long): MatchReview? {
        val file=file(id)
        if(!file.exists()) return null
        require(file.isFile && file.length() in 1..MAX_BYTES) { "저장된 경기 기록의 크기를 확인해 주세요" }
        val bytes=file.inputStream().use { input ->
            val out=java.io.ByteArrayOutputStream()
            val buffer=ByteArray(8_192)
            while(true) {
                val count=input.read(buffer)
                if(count<0) break
                require(out.size()+count<=MAX_BYTES) { "경기 기록이 너무 큽니다" }
                out.write(buffer,0,count)
            }
            out.toByteArray()
        }
        require(bytes.size<=MAX_BYTES) { "경기 기록이 너무 큽니다" }
        val text=Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        return json.decodeFromString<MatchReview>(text).also { r ->
            r.validate()
            require(r.captureId==id && r.sourceSha256==sha256 && r.durationMs==durationMs) { "원본 영상이 바뀌어 기존 경기 기록을 적용할 수 없습니다" }
        }
    }

    @Synchronized fun save(review: MatchReview) {
        review.validate()
        val target=file(review.captureId)
        val bytes=json.encodeToString(review).toByteArray(Charsets.UTF_8)
        require(bytes.size<=MAX_BYTES) { "경기 기록이 너무 큽니다" }
        check(root.isDirectory || root.mkdirs()) { "경기 기록 저장 폴더를 만들 수 없습니다" }
        val temp=File.createTempFile("match-", ".part",root)
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            check(temp.renameTo(target)) { "경기 기록을 저장하지 못했습니다" }
        } finally { temp.delete() }
    }

    @Synchronized fun delete(id: String) { val target=file(id); check(!target.exists() || target.delete()) { "경기 기록을 삭제하지 못했습니다" } }
    companion object { const val MAX_BYTES=2_000_000 }
}
