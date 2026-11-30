package com.upphysical.app

import android.app.Application
import com.upphysical.app.account.KakaoLoginSdk

class UpPhysicalApplication:Application() {
 override fun onCreate(){super.onCreate();KakaoLoginSdk.initialize(this)}
}
