package com.upphysical.app.community

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A fresh instance belongs to exactly one in-memory account session. */
internal class CommunityDrafts {
 var title by mutableStateOf("")
 var body by mutableStateOf("")
 var reportDetail by mutableStateOf("")
 var publishConfirmed by mutableStateOf(false)
 fun clear(){title="";body="";reportDetail="";publishConfirmed=false}
}
