package app.bulkupload

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await
import java.io.IOException
import java.security.MessageDigest

/** Google sign-in through Play services. No password or long-lived token is ever held by this app. */
class Google(private val context: Context, private val queue: Queue) : Tokens {
    private val client = Identity.getAuthorizationClient(context)

    /** Returns the consent screen to show, or null when access is already granted. */
    suspend fun authorize(account: String): PendingIntent? {
        val result = request(account)
        if (result.hasResolution()) return result.pendingIntent
        checkGranted(result)
        return null
    }

    fun finishConsent(data: Intent?) = try {
        checkGranted(client.getAuthorizationResultFromIntent(data))
    } catch (e: ApiException) {
        throw explain(e)
    }

    override suspend fun get(): String {
        val account = queue.data.value.account ?: throw HaltException("צריך להתחבר לחשבון גוגל.")
        val result = request(account)
        if (result.hasResolution()) throw HaltException("ההתחברות לגוגל פגה. התחבר שוב.")
        return result.accessToken ?: throw HaltException("ההתחברות לגוגל פגה. התחבר שוב.")
    }

    override suspend fun invalidate(token: String) {
        try {
            client.clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
        } catch (e: ApiException) {
            throw explain(e)
        }
    }

    private suspend fun request(account: String): AuthorizationResult = try {
        client.authorize(
            AuthorizationRequest.builder()
                .setRequestedScopes(SCOPES.map(::Scope))
                .setAccount(Account(account, "com.google"))
                .build()
        ).await()
    } catch (e: ApiException) {
        throw explain(e)
    }

    private fun checkGranted(result: AuthorizationResult) {
        if (!result.grantedScopes.containsAll(SCOPES)) {
            throw HaltException("צריך לסמן את כל ההרשאות של יוטיוב במסך של גוגל. התחבר שוב.")
        }
    }

    private fun explain(e: ApiException): Exception = when (e.statusCode) {
        CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT -> IOException(e)
        CommonStatusCodes.CANCELED -> HaltException("ההתחברות בוטלה.")
        else -> HaltException(
            "גוגל דחתה את ההתחברות (${e.statusCode}). בדוק שההגדרה ב-Google Cloud תואמת לפרטים שבמסך \"הגדרה ראשונית\". ${e.message.orEmpty()}"
        )
    }

    companion object {
        val SCOPES = listOf(
            "https://www.googleapis.com/auth/youtube.upload",
            "https://www.googleapis.com/auth/youtube.readonly",
        )

        /** SHA-1 of the certificate this copy was signed with, as Google Cloud asks for it. */
        fun fingerprint(context: Context): String {
            val info = context.packageManager
                .getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val cert = info.signingInfo?.apkContentsSigners?.firstOrNull() ?: return ""
            return MessageDigest.getInstance("SHA-1").digest(cert.toByteArray())
                .joinToString(":") { "%02X".format(it) }
        }
    }
}
