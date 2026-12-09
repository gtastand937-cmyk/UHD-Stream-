package com.moviebox.app.providers

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * DNS used only by the provider clients. Tries the system resolver first and falls back to
 * Cloudflare / Google DNS-over-HTTPS when a host cannot be resolved (some ISPs block provider hosts).
 * Replaces AnyFilm's settings-driven AppDohDns so no AnyFilm preferences class is needed.
 */
object AppDohDns : Dns {
    private val bootstrap by lazy { OkHttpClient.Builder().build() }

    private val resolvers: List<DnsOverHttps> by lazy {
        listOf(
            DnsOverHttps.Builder().client(bootstrap)
                .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
                .bootstrapDnsHosts(
                    InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1")
                ).build(),
            DnsOverHttps.Builder().client(bootstrap)
                .url("https://dns.google/dns-query".toHttpUrl())
                .bootstrapDnsHosts(
                    InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4")
                ).build()
        )
    }

    override fun lookup(hostname: String): List<InetAddress> {
        try {
            val r = Dns.SYSTEM.lookup(hostname)
            if (r.isNotEmpty()) return r
        } catch (_: UnknownHostException) {
        }
        for (d in resolvers) {
            try {
                val r = d.lookup(hostname)
                if (r.isNotEmpty()) return r
            } catch (_: Exception) {
            }
        }
        throw UnknownHostException("Unable to resolve $hostname")
    }
}
