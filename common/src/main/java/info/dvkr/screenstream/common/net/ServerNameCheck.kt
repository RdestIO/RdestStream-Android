package info.dvkr.screenstream.common.net

import android.annotation.SuppressLint
import android.net.http.X509TrustManagerExtensions
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The name a TLS server (HTTPS, RTSPS) has to prove, after RFC 6125 and RFC 2818: a DNS host needs a matching dNSName among the
 * certificate's subject alternative names, an IP host a matching iPAddress. The subject's common name never counts, and a certificate
 * without a name of the host's type is refused.
 */
public sealed interface ServerIdentity {

    /** Lower case, without a trailing dot. Sent as SNI. */
    public data class Dns(val name: String) : ServerIdentity

    /** IPv4 or IPv6; an IPv4-mapped IPv6 literal is the IPv4 address. Never sent as SNI: RFC 6066 allows host names only. */
    public data class Ip(val address: InetAddress) : ServerIdentity {
        override fun toString(): String = "Ip(${address.hostAddress})"
    }

    /** The DNS name, or the address without brackets. */
    public val host: String
        get() = when (this) {
            is Dns -> name
            is Ip -> address.hostAddress.orEmpty()
        }

    public companion object {

        /** The identity of the host of [url] as `java.net.URI` reads it; null when it has none or [of] refuses it. */
        public fun ofUrl(url: String): ServerIdentity? = try {
            URI(url.trim()).host?.let(::of)
        } catch (cause: URISyntaxException) {
            null
        }

        /**
         * Null for a host that is neither a DNS name nor an IP literal, also for an IPv6 literal with a zone. A host whose last label is
         * a number (decimal digits, or `0x` and hex digits) is an IPv4 address only as four decimal octets without leading zeros:
         * `127.1`, `010.0.0.1` or `0x7f000001`, which resolvers read in different ways, are null. A name loses one trailing dot. An IPv6
         * literal may come in brackets, as `java.net.URI` keeps it.
         */
        public fun of(host: String): ServerIdentity? {
            val text = host.trim().lowercase(Locale.ROOT)
            if (text.startsWith('[')) return if (text.endsWith(']')) ipv6(text.substring(1, text.length - 1))?.let(::Ip) else null
            if (':' in text) return ipv6(text)?.let(::Ip)
            val name = text.removeSuffix(".")
            val labels = name.split('.')
            if (name.isEmpty() || labels.any { it.isEmpty() || !it.all(::isHostChar) }) return null
            if (isNumber(labels.last())) return if (name == text) ipv4(name)?.let(::Ip) else null
            return Dns(name)
        }

        /** An iPAddress subject alternative name as the platform renders it, e.g. `203.0.113.5` or `2001:db8:0:0:0:0:0:1`. */
        public fun address(text: String): InetAddress? = if (':' in text) ipv6(text) else ipv4(text)

        private fun isHostChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_'

        private fun isNumber(label: String): Boolean =
            label.all(Char::isDigit) || (label.startsWith("0x") && label.drop(2).all { it in '0'..'9' || it in 'a'..'f' })

        // Only hex digits, ':' and '.' reach the resolver, so it never does a DNS lookup here. A dotted tail follows the IPv4 rule.
        private fun ipv6(literal: String): InetAddress? {
            if (literal.isEmpty() || literal.any { !(it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.') }) return null
            if ('.' in literal && !IPV4.matches(literal.substringAfterLast(':'))) return null
            return try {
                InetAddress.getByName(literal)
            } catch (cause: UnknownHostException) {
                null
            }
        }

        // Four decimal octets without leading zeros, so every resolver reads the same address.
        private fun ipv4(literal: String): InetAddress? {
            if (!IPV4.matches(literal)) return null
            val octets = literal.split('.').map { it.toInt() }
            if (octets.any { it > 255 }) return null
            return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
        }

        private val IPV4 = Regex("""(0|[1-9]\d{0,2})(\.(0|[1-9]\d{0,2})){3}""")
    }
}

internal object ServerNames {

    private const val DNS_NAME = 2
    private const val IP_ADDRESS = 7

    /** True when [certificate] names [identity] ([matches] on its subject alternative names); an unreadable extension names nothing. */
    fun matches(identity: ServerIdentity, certificate: X509Certificate): Boolean {
        val names = try {
            certificate.subjectAlternativeNames
        } catch (cause: CertificateParsingException) {
            return false
        }
        return matches(identity, names)
    }

    /** [names] as `X509Certificate.getSubjectAlternativeNames` returns them: a DNS host needs a dNSName, an IP host an iPAddress. */
    fun matches(identity: ServerIdentity, names: Collection<List<*>>?): Boolean {
        if (names == null) return false
        return when (identity) {
            is ServerIdentity.Dns -> names.any { it.type() == DNS_NAME && dnsNameMatches(it.value() ?: return@any false, identity.name) }
            is ServerIdentity.Ip -> names.any { name ->
                name.type() == IP_ADDRESS && name.value()?.let(ServerIdentity::address)?.let { sameAddress(it, identity.address) } == true
            }
        }
    }

    /**
     * [pattern] (a dNSName) against [host] (lower case, no trailing dot). A wildcard is allowed only as the whole left-most label, stands
     * for exactly one label and needs at least two labels after it: `*.example.com` matches `rtc.example.com`, but not `example.com` or
     * `a.rtc.example.com`; `*.com`, `r*.example.com` and `rtc.*.com` match nothing.
     */
    fun dnsNameMatches(pattern: String, host: String): Boolean {
        val name = pattern.trimEnd('.').lowercase(Locale.ROOT)
        if (name.isEmpty() || host.isEmpty()) return false
        if ('*' !in name) return name == host
        if (!name.startsWith("*.") || name.indexOf('*', 1) >= 0) return false
        val suffix = name.substring(1)
        if (suffix.count { it == '.' } < 2 || !host.endsWith(suffix)) return false
        val label = host.substring(0, host.length - suffix.length)
        return label.isNotEmpty() && '.' !in label
    }

    private fun sameAddress(a: InetAddress, b: InetAddress): Boolean = (a is Inet6Address) == (b is Inet6Address) && a.address.contentEquals(b.address)

    private fun List<*>.type(): Int? = getOrNull(0) as? Int
    private fun List<*>.value(): String? = getOrNull(1) as? String
}

/** Validates a server's chain; [validate] throws [CertificateException] when it is not trusted. */
public interface ChainValidator {

    /** [host] is the DNS name or the address without brackets. */
    public fun validate(chain: Array<X509Certificate>, authType: String, host: String)

    public fun acceptedIssuers(): Array<X509Certificate>

    public companion object {
        /** The chain check of [trustManager], which ignores the host: for tests that bring their own trust anchors. */
        public fun of(trustManager: X509TrustManager): ChainValidator = object : ChainValidator {
            override fun validate(chain: Array<X509Certificate>, authType: String, host: String) = trustManager.checkServerTrusted(chain, authType)
            override fun acceptedIssuers(): Array<X509Certificate> = trustManager.acceptedIssuers
        }
    }
}

/**
 * The trust manager of every TLS connection to a server (HTTPS and RTSPS): the chain through [validator], then the leaf against
 * [identity] by [ServerNames.matches]. Fails closed: an empty chain, or a leaf without a matching name of the host's type, throws.
 */
// Chain validation is delegated to the platform trust manager first (PlatformChainValidator); this class only adds the host-name check.
@SuppressLint("CustomX509TrustManager")
public class HostVerifyingTrustManager(
    private val identity: ServerIdentity,
    private val validator: ChainValidator = PlatformChainValidator
) : X509TrustManager {

    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) throw CertificateException("no server certificate")
        validator.validate(chain, authType ?: "UNKNOWN", identity.host)
        if (!ServerNames.matches(identity, chain[0])) throw CertificateException("certificate not issued for ${identity.host}")
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?): Unit =
        throw CertificateException("client certificates are not checked here")

    override fun getAcceptedIssuers(): Array<X509Certificate> = validator.acceptedIssuers()

    public companion object {
        /** For the host of [url]; [ServerUrlRefusedException] when [ServerIdentity.ofUrl] finds none. */
        public fun forUrl(url: String, validator: ChainValidator = PlatformChainValidator): HostVerifyingTrustManager =
            HostVerifyingTrustManager(ServerIdentity.ofUrl(url) ?: throw ServerUrlRefusedException(ServerUrlPolicy.Verdict.INVALID, url), validator)
    }
}

/**
 * Android's trust store through [X509TrustManagerExtensions], which takes the host, so the Network Security Config applies per host.
 * Created on first use; JVM tests bring their own trust anchors.
 */
public object PlatformChainValidator : ChainValidator {

    private val trustManager: X509TrustManager by lazy {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private val extensions: X509TrustManagerExtensions by lazy { X509TrustManagerExtensions(trustManager) }

    override fun validate(chain: Array<X509Certificate>, authType: String, host: String) {
        extensions.checkServerTrusted(chain, authType, host)
    }

    override fun acceptedIssuers(): Array<X509Certificate> = trustManager.acceptedIssuers
}
