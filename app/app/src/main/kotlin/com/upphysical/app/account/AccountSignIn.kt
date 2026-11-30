package com.upphysical.app.account

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import com.upphysical.app.R
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable internal fun AccountSignIn(serverUrl:String,account:AccountViewModel,scrollable:Boolean=true) {
 val context=LocalContext.current
 var url by remember(serverUrl){mutableStateOf(initialAccountServerUrl(serverUrl,account.lastUrl,KakaoLoginSdk.config))}
 var email by remember{mutableStateOf("")};var password by remember{mutableStateOf("")};var signup by remember{mutableStateOf(false)}
 DisposableEffect(Unit){onDispose{email="";password="";account.cancelPendingLogin()}}
 val scrollState=rememberScrollState()
 Column(if(scrollable)Modifier.verticalScroll(scrollState)else Modifier,verticalArrangement=Arrangement.spacedBy(12.dp)) {
  Text("로그인하고 다른 회원과 함께해 보세요")
  account.notice?.let{Text(it);TextButton(onClick=account::clearNotice){Text("확인")}}
  if(account.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
  OutlinedTextField(url,{url=it},label={Text("서버 주소")},placeholder={Text("https://서버주소")},singleLine=true,enabled=!account.busy,modifier=Modifier.fillMaxWidth())
  Box(Modifier.width(224.dp).height(48.dp).clickable(enabled=!account.busy&&KakaoLoginSdk.ready&&KakaoLoginSdk.config.permits(url),role=Role.Button){password="";account.loginKakao(url,KakaoLoginSdk.gateway(context))},contentAlignment=Alignment.Center){
   Image(painterResource(R.drawable.kakao_login_kr_medium),contentDescription="카카오 로그인",modifier=Modifier.width(224.dp).height(46.dp))
  }
  if(!KakaoLoginSdk.ready)Text("카카오 로그인은 앱 설정 후 사용할 수 있습니다",style=MaterialTheme.typography.bodySmall)
  else if(!KakaoLoginSdk.config.permits(url))Text("카카오 로그인에 등록된 HTTPS 서버 주소를 입력해 주세요",style=MaterialTheme.typography.bodySmall)
  OutlinedTextField(email,{email=it},label={Text("이메일")},singleLine=true,enabled=!account.busy,modifier=Modifier.fillMaxWidth())
  OutlinedTextField(password,{password=it},label={Text("비밀번호 · 6자 이상")},singleLine=true,visualTransformation=PasswordVisualTransformation(),enabled=!account.busy,modifier=Modifier.fillMaxWidth())
  Button(onClick={account.login(url,email,password,signup);password=""},enabled=!account.busy&&email.isNotBlank()&&password.codePointCount(0,password.length)>=6,modifier=Modifier.fillMaxWidth()){Text(if(signup)"회원가입" else "로그인")}
  TextButton(onClick={signup=!signup},enabled=!account.busy){Text(if(signup)"이미 계정이 있어요 · 로그인" else "처음이에요 · 회원가입")}
  Text("이메일은 다른 회원에게 공개하지 않아요. 비밀번호와 로그인 정보는 기기에 저장하지 않아요.",style=MaterialTheme.typography.bodySmall)
 }
}
