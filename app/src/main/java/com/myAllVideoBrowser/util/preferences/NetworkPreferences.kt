package com.myAllVideoBrowser.util.preferences

import android.content.SharedPreferences
import androidx.core.content.edit
import com.google.gson.Gson
import com.myAllVideoBrowser.data.local.GeneratedProxyCreds
import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.util.AppLogger

    private const val IS_PROXY_TURN_ON = "IS_PROXY_TURN_ON"
    private const val USER_PROXY_CHAIN = "USER_PROXY_CHAIN"
    private const val GENERATED_CREDENTIALS = "GENERATED_CREDENTIALS"
    private const val IS_DOH_ON = "IS_DOH_ON"
    private const val SELECTED_DNS_PROVIDER = "SELECTED_DNS_PROVIDER"
    private const val CUSTOM_DNS_URL = "CUSTOM_DNS_URL"

internal class NetworkPreferences(
    private val sharedPreferences: SharedPreferences,
    private val gson: Gson
) {
    fun getIsProxyOn(): Boolean {
        return sharedPreferences.getBoolean(IS_PROXY_TURN_ON, false)
    }

    fun setIsProxyOn(isTurnedOn: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_PROXY_TURN_ON, isTurnedOn)
        }
    }

    fun getUserProxyChain(): Array<Proxy> {
        val proxyString = sharedPreferences.getString(USER_PROXY_CHAIN, null)
        if (proxyString != null) {
            try {
                val proxies = gson.fromJson(proxyString, Array<Proxy>::class.java)
                return proxies
            } catch (e: Throwable) {
                AppLogger.w("Invalid saved proxy configuration: ${e.javaClass.simpleName}")
            }
        }
        return arrayOf(Proxy.noProxy())
    }

    fun saveUserProxyChain(proxies: Array<Proxy>) {
        val proxyString = gson.toJson(proxies)
        sharedPreferences.edit {
            putString(USER_PROXY_CHAIN, proxyString)
        }
    }

    fun setGeneratedCreds(creds: GeneratedProxyCreds) {
        sharedPreferences.edit {
            putString(GENERATED_CREDENTIALS, creds.toJson())
        }
    }

    fun getGeneratedCreds(): GeneratedProxyCreds {
        val creds = sharedPreferences.getString(GENERATED_CREDENTIALS, null)
        return if (creds != null) {
            val saved = GeneratedProxyCreds.fromJson(creds)

            val hasSpecialChar = saved.localPassword.any { !it.isLetterOrDigit() }
            if (hasSpecialChar) {
                val newCreds = GeneratedProxyCreds.generateProxyCredentials()
                setGeneratedCreds(newCreds)
                return newCreds
            }
            saved
        } else {
            val initialCreds = GeneratedProxyCreds.generateProxyCredentials()
            setGeneratedCreds(initialCreds)
            initialCreds
        }
    }

    fun getIsDohOn(): Boolean {
        return sharedPreferences.getBoolean(IS_DOH_ON, false)
    }

    fun setIsDohOn(isOn: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_DOH_ON, isOn)
        }
    }

    fun saveSelectedDnsProvider(providerName: String) {
        sharedPreferences.edit {
            putString(SELECTED_DNS_PROVIDER, providerName)
        }
    }

    fun getSelectedDnsProvider(): String? {
        return sharedPreferences.getString(SELECTED_DNS_PROVIDER, null)
    }

    fun saveCustomDnsUrl(url: String) {
        sharedPreferences.edit {
            putString(CUSTOM_DNS_URL, url)
        }
    }

    fun getCustomDnsUrl(): String {
        return sharedPreferences.getString(CUSTOM_DNS_URL, "") ?: ""
    }
}
