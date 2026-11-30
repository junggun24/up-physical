package com.upphysical.app.account

/** Choose only the login form's initial value; never changes global server settings. */
internal fun initialAccountServerUrl(serverUrl:String,lastUrl:String,kakao:KakaoLoginConfig):String=when {
 serverUrl.isNotBlank()->serverUrl
 lastUrl.isNotBlank()->lastUrl
 kakao.configured->kakao.apiOrigin
 else->""
}
