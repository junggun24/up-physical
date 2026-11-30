package com.upphysical.app.matchrecords

import kotlin.test.*

class RecordApprovalRuleTest {
 @Test fun oldPendingDoublesKeepsItsFourPersonRequirement(){
  val rule=RecordApprovalRule(1,4,4)
  assertEquals("4명 모두",rule.requirement())
  assertFailsWith<IllegalArgumentException>{RecordApprovalRule(1,4,3)}
 }
 @Test fun newDoublesRequiresAnyThreeWithNoAuthorSpecialCase(){
  val rule=RecordApprovalRule(2,4,3)
  assertEquals("4명 중 3명",rule.requirement())
  assertTrue(rule.canVote(7,7,true,false,"pending"))
 }
 @Test fun singlesStillRequiresBothParticipants(){
  assertEquals("2명 모두",RecordApprovalRule(2,2,2).requirement())
  assertFailsWith<IllegalArgumentException>{RecordApprovalRule(2,2,1)}
 }
 @Test fun correctionHoldAndStaleDisplayedVersionNeverEnableVote(){
  val rule=RecordApprovalRule(2,4,3)
  assertFalse(rule.canVote(8,7,true,false,"pending"))
  assertFalse(rule.canVote(8,8,true,true,"pending"))
  assertFalse(rule.canVote(8,8,false,false,"pending"))
  assertFalse(rule.canVote(8,8,true,false,"confirmed"))
 }
 @Test fun onlyRequestersExplicitLatestCorrectedApprovalCanResolveTheirHold(){
  val rule=RecordApprovalRule(2,4,3)
  assertTrue(rule.canVote(9,9,true,true,"pending",canResolveOwnHold=true))
  assertFalse(rule.canVote(9,8,true,true,"pending",canResolveOwnHold=true))
  assertFalse(rule.canVote(9,9,false,true,"pending",canResolveOwnHold=true))
 }
}
