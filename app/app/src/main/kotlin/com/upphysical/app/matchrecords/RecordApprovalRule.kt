package com.upphysical.app.matchrecords

/** Render the policy frozen by the server; only server status declares a result confirmed. */
internal data class RecordApprovalRule(val policyVersion:Int,val participants:Int,val required:Int) {
 init{
  require(policyVersion in 1..2&&participants in listOf(2,4))
  require(required==if(policyVersion==1||participants==2)participants else 3)
 }
 fun requirement()=if(required==participants)"${participants}명 모두"else "${participants}명 중 ${required}명"
 fun canVote(currentVersion:Long,displayedVersion:Long,isParticipant:Boolean,correctionHold:Boolean,status:String,canResolveOwnHold:Boolean=false)=
  currentVersion>0&&currentVersion==displayedVersion&&isParticipant&&(!correctionHold||canResolveOwnHold)&&status=="pending"
}
