package com.upphysical.app.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Shared by feature screens through the activity's ViewModelStore. */
internal class AccountViewModel:ViewModel() {
 var session by mutableStateOf<AccountSession?>(null);private set
 var busy by mutableStateOf(false);private set
 var notice by mutableStateOf<String?>(null);private set
 var lastUrl by mutableStateOf("");private set
 private var externalUrl:String?=null
 private var generation=0L
 private var job:Job?=null
 fun observeServer(url:String){if(externalUrl!=null&&externalUrl!=url){logout();lastUrl=url};externalUrl=url}
 fun login(url:String,email:String,password:String,signup:Boolean){
  if(busy)return
  logout();busy=true;notice=null;val current=generation
  job=viewModelScope.launch{try{val signed=AccountClient(url).authenticate(email,password,signup);if(current==generation){lastUrl=signed.origin;session=signed}}catch(e:CancellationException){throw e}catch(e:Exception){if(current==generation)notice=when(e){is AccountInputException,is ApiHttpException->e.message;else->"로그인 응답을 확인하지 못했습니다. 잠시 후 다시 시도해 주세요"}}finally{if(current==generation)busy=false}}
 }
 fun loginKakao(url:String,sdk:KakaoLoginGateway){
  if(busy)return
  if(!KakaoLoginSdk.config.permits(url)){notice="카카오 로그인은 설정된 HTTPS 서버에서만 사용할 수 있습니다";return}
  logout();busy=true;notice=null;val current=generation
  job=viewModelScope.launch{try{
   val signed=authenticateWithKakao(KakaoLoginSdk.config,url,sdk){origin,token->AccountClient(origin).authenticateKakao(token,KakaoLoginSdk.config)}
   if(current==generation){lastUrl=signed.origin;session=signed}
  }catch(_:KakaoLoginCancelled){if(current==generation)notice="카카오 로그인을 취소했습니다"}
   catch(e:CancellationException){throw e}
   catch(e:Exception){if(current==generation)notice=when(e){is AccountInputException,is ApiHttpException->e.message;else->"카카오 로그인을 완료하지 못했습니다. 다시 시도해 주세요"}}
   finally{sdk.clear();if(current==generation)busy=false}}
 }
 fun logout(){generation++;job?.cancel();job=null;session=null;busy=false;notice=null;KakaoLoginSdk.clear()}
 fun cancelPendingLogin(){if(session==null)logout()}
 fun expire(){logout();notice="로그인이 만료됐습니다. 다시 로그인해 주세요"}
 fun clearNotice(){notice=null}
 override fun onCleared(){logout();super.onCleared()}
}
