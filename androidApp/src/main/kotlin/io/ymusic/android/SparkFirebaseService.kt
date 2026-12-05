package io.ymusic.android

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Receives the admin's broadcast as Firebase push and posts it, even when the app is closed. */
class SparkFirebaseService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        SparkAdmin.handleNewFcmToken(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        SparkAdmin.handleFcm(applicationContext, message.data)
    }
}
