package com.upphysical.app.pose

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.IOException

/** Bound to the one selected document. Embedded URLs or references to adjacent files cannot open. */
internal fun localMediaDataSource(context: Context, uri: Uri): DataSource.Factory {
    require(uri.scheme == "content" || uri.scheme == "file") { "기기에 있는 영상을 선택해 주세요" }
    return DataSource.Factory {
        val delegate = if (uri.scheme == "content") ContentDataSource(context) else FileDataSource()
        object : DataSource by delegate {
            override fun open(dataSpec: DataSpec): Long {
                if (dataSpec.uri != uri) throw IOException("선택한 영상 외부의 데이터는 읽을 수 없습니다")
                return delegate.open(dataSpec)
            }
        }
    }
}

internal fun openLocalCompatExtractor(context: Context, uri: Uri): MediaExtractorCompat {
    val extractor = MediaExtractorCompat(DefaultExtractorsFactory(), localMediaDataSource(context, uri))
    try {
        extractor.setDataSource(uri, 0L)
        return extractor
    } catch (error: Throwable) {
        extractor.release()
        throw error
    }
}
