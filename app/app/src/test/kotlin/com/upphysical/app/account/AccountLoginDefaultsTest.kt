package com.upphysical.app.account

import kotlin.test.*

class AccountLoginDefaultsTest {
 private val configured=KakaoLoginConfig("a".repeat(32),"https://registered.example/")
 @Test fun explicitServerAlwaysWins(){
  assertEquals("https://custom.example/",initialAccountServerUrl("https://custom.example/","https://previous.example/",configured))
 }
 @Test fun previousAccountOriginWinsOverKakaoDefault(){
  assertEquals("https://previous.example/",initialAccountServerUrl("  ","https://previous.example/",configured))
 }
 @Test fun onlyConfiguredKakaoOriginFillsAnOtherwiseBlankForm(){
  assertEquals("https://registered.example/",initialAccountServerUrl("","",configured))
  for(config in listOf(KakaoLoginConfig("","https://registered.example/"),KakaoLoginConfig("a".repeat(32),""),KakaoLoginConfig("a".repeat(32),"http://registered.example/"))){
   assertEquals("",initialAccountServerUrl(""," ",config))
  }
 }
}
