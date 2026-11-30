package com.upphysical.app.community

import kotlin.test.*

class CommunityDraftsTest {
 @Test fun logoutDisposalErasesPrivateTextAndPublicationConsent(){
  val drafts=CommunityDrafts().apply{title="회원 A 제목";body="다른 회원에게 보이면 안 되는 초안";reportDetail="개인 신고 설명";publishConfirmed=true}
  drafts.clear()
  assertEquals("",drafts.title);assertEquals("",drafts.body);assertEquals("",drafts.reportDetail);assertFalse(drafts.publishConfirmed)
  // A new account gets its own state holder; consent never carries over.
  val next=CommunityDrafts();assertEquals("",next.body);assertFalse(next.publishConfirmed)
 }
}
