package com.upphysical.app.tennis.match

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.upphysical.app.motionviewer.verifiedOriginal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class MatchReviewViewModel(
    private val app: Application,private val captureId: String,private val uri: Uri,
    private val sourceSha256: String,private val durationMs: Long,
) : ViewModel() {
    private val store=MatchReviewStore(File(app.filesDir,"match-reviews-v1"))
    var review by mutableStateOf<MatchReview?>(null); private set
    var busy by mutableStateOf(false); private set
    var verified by mutableStateOf(false); private set
    var dirty by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null); private set
    private var work: Job?=null

    fun open() {
        if(work?.isActive==true) return
        work=viewModelScope.launch {
            busy=true; verified=false; message=null
            try {
                require(uri.scheme=="file" || uri.scheme=="content") { "기기에 있는 원본 영상을 선택해 주세요" }
                require(verifiedOriginal(app,uri,sourceSha256)) { "원본 영상이 바뀌어 기록을 열 수 없습니다" }
                if(review==null) review=withContext(Dispatchers.IO) {
                    store.load(captureId,sourceSha256,durationMs) ?: MatchReview(captureId=captureId,sourceSha256=sourceSha256,durationMs=durationMs).also { it.validate() }
                }
                verified=true
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { message=e.message ?: "원본과 경기 기록을 열 수 없습니다" }
            finally { busy=false }
        }
    }

    fun change(update: (MatchReview)->MatchReview) {
        if(busy || !verified) return
        try { review=update(requireNotNull(review)).also { it.validate() }; dirty=true; message="저장하지 않은 변경이 있습니다" }
        catch(e: IllegalArgumentException) { message=e.message ?: "기록을 확인해 주세요" }
    }

    fun save() {
        val snapshot=review ?: return
        if(busy || !verified) return
        work=viewModelScope.launch {
            busy=true; message=null
            try {
                require(verifiedOriginal(app,uri,sourceSha256)) { "원본 영상이 바뀌어 저장을 중단했습니다" }
                withContext(Dispatchers.IO) { store.save(snapshot) }
                dirty=false; message="이 기기에 경기 기록을 저장했습니다"
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { verified=false; message=e.message ?: "경기 기록을 저장하지 못했습니다" }
            finally { busy=false }
        }
    }

    fun discardUnsaved() { review=null; dirty=false; verified=false }

    fun deleteSaved() {
        if(busy) return
        work=viewModelScope.launch {
            busy=true
            try {
                withContext(Dispatchers.IO) { store.delete(captureId) }
                review=null; dirty=false; verified=false; message="저장한 경기 기록을 삭제했습니다. 원본 영상은 유지됩니다"
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { message=e.message ?: "경기 기록을 삭제하지 못했습니다" }
            finally { busy=false }
        }
    }
}
