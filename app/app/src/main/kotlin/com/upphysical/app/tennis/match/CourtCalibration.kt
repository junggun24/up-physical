package com.upphysical.app.tennis.match

import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
internal data class ImagePoint(val x: Double, val y: Double) {
    init { require(x.isFinite() && y.isFinite() && x in 0.0..1.0 && y in 0.0..1.0) { "영상 안의 위치를 선택해 주세요" } }
}

internal data class CourtPoint(val x: Double, val y: Double)

/** Outer DOUBLES baseline corners, near-left/right then far-right/left.
 * ITF Rules of Tennis Rule1:23.77m long,10.97m doubles,8.23m singles.
 * https://www.itftennis.com/media/15604/atp-2026-rulebook.pdf
 * This flat-ground projection must never be used for airborne balls.
 */
internal class CourtCalibration(val corners: List<ImagePoint>) {
    private val h: DoubleArray
    private val origin: ImagePoint
    private val denominatorSign: Double

    init {
        require(corners.size == 4) { "복식 코트 바깥 모서리 네 곳을 순서대로 선택해 주세요" }
        val crosses=corners.indices.map { i ->
            val a=corners[i]; val b=corners[(i+1)%4]; val c=corners[(i+2)%4]
            (b.x-a.x)*(c.y-b.y)-(b.y-a.y)*(c.x-b.x)
        }
        require(crosses.all { it < -0.0001 } && corners[0].x<corners[1].x && corners[3].x<corners[2].x &&
            corners[0].y+corners[1].y>corners[2].y+corners[3].y) { "가까운 왼쪽→오른쪽→먼 오른쪽→왼쪽 순서와 코트 모양을 확인해 주세요" }
        val area=abs(corners.indices.sumOf { i ->
            val a=corners[i]; val b=corners[(i+1)%4]; a.x*b.y-a.y*b.x
        })/2
        require(area >= .005) { "코트가 너무 작거나 일직선입니다. 전체 코트가 보이는 영상을 사용해 주세요" }
        origin=ImagePoint(corners.map { it.x }.average(),corners.map { it.y }.average())
        val target=listOf(CourtPoint(0.0,0.0),CourtPoint(WIDTH_M,0.0),CourtPoint(WIDTH_M,LENGTH_M),CourtPoint(0.0,LENGTH_M))
        val rows=Array(8) { DoubleArray(9) }
        corners.zip(target).forEachIndexed { i,(s,t) ->
            val x=s.x-origin.x; val y=s.y-origin.y
            rows[2*i]=doubleArrayOf(x,y,1.0,0.0,0.0,0.0,-t.x*x,-t.x*y,t.x)
            rows[2*i+1]=doubleArrayOf(0.0,0.0,0.0,x,y,1.0,-t.y*x,-t.y*y,t.y)
        }
        for (col in 0..7) {
            val pivot=(col..7).maxBy { abs(rows[it][col]) }
            require(abs(rows[pivot][col])>1e-10) { "코트 보정값이 불안정합니다. 네 모서리를 다시 선택해 주세요" }
            val swap=rows[col]; rows[col]=rows[pivot]; rows[pivot]=swap
            val value=rows[col][col]
            for (j in col..8) rows[col][j]/=value
            for (i in 0..7) if(i!=col) {
                val factor=rows[i][col]
                for(j in col..8) rows[i][j]-=factor*rows[col][j]
            }
        }
        h=DoubleArray(9) { if(it==8) 1.0 else rows[it][8] }
        require(h.all { it.isFinite() }) { "코트를 보정할 수 없습니다" }
        val first=h[6]*(corners[0].x-origin.x)+h[7]*(corners[0].y-origin.y)+1
        denominatorSign=if(first>=0) 1.0 else -1.0
        require(corners.all { project(it)!=null }) { "코트가 투영 범위를 벗어났습니다" }
    }

    fun project(point: ImagePoint): CourtPoint? {
        val px=point.x-origin.x; val py=point.y-origin.y
        val divisor=h[6]*px+h[7]*py+1
        if(!divisor.isFinite() || divisor*denominatorSign<1e-7) return null
        val x=(h[0]*px+h[1]*py+h[2])/divisor
        val y=(h[3]*px+h[4]*py+h[5])/divisor
        // Extrapolation near a perspective horizon cannot establish a location.
        if(!x.isFinite() || !y.isFinite() || x !in -30.0..40.97 || y !in -30.0..53.77) return null
        return CourtPoint(x,y)
    }

    companion object { const val WIDTH_M=10.97; const val LENGTH_M=23.77; const val SINGLES_WIDTH_M=8.23 }
}
