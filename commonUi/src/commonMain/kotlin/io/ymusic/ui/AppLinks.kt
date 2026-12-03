package io.ymusic.ui

import io.ymusic.remoteconfig.RemoteConfigData

/** The app's links and contact address: the remote config's value when it sends one, else the built-in one. */
internal class AppLinks(config: RemoteConfigData?) {
    val website: String = config?.features?.websiteUrl ?: "https://t.me/pearlspark"
    val telegram: String = config?.features?.telegramUrl ?: "https://t.me/pearlspark"
    val feedbackEmail: String = config?.features?.feedbackEmail ?: ""
    val feedbackIssue: String = config?.features?.feedbackIssueUrl ?: "https://github.com/noob-dev7/SparkMusic/issues/new"
    val sourceCode: String = config?.features?.sourceCodeUrl ?: "https://github.com/noob-dev7/SparkMusic"
    val terms: String = config?.features?.termsUrl ?: "https://t.me/pearlspark"
    val changelog: String = config?.features?.changelogUrl ?: "https://t.me/pearlspark"
}
