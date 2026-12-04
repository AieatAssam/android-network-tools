package net.aieat.netswissknife.core.network.dns

/**
 * Represents a DNS server to use for lookups.
 * Includes well-known public resolvers and support for custom server addresses.
 */
@Suppress("kotlin:S1313") // Public resolver addresses are this type's data.
sealed class DnsServer {
    /**
     * Uses the device's configured DNS resolver.
     * [serverAddresses] must be populated by the app layer (via ConnectivityManager / LinkProperties)
     * before performing a lookup. If empty the repository returns an explicit
     * error because the actual system resolver is unknown.
     */
    data class System(
        val serverAddresses: List<String> = emptyList(),
        val privateDnsActive: Boolean = false,
        val privateDnsHost: String? = null
    ) : DnsServer()

    /** Google Public DNS – 8.8.8.8 / 8.8.4.4 */
    object Google : DnsServer() {
        const val PRIMARY = "8.8.8.8"
        const val SECONDARY = "8.8.4.4"
    }

    /** Cloudflare DNS – 1.1.1.1 / 1.0.0.1 */
    object Cloudflare : DnsServer() {
        const val PRIMARY = "1.1.1.1"
        const val SECONDARY = "1.0.0.1"
    }

    /** OpenDNS – 208.67.222.222 / 208.67.220.220 */
    object OpenDns : DnsServer() {
        const val PRIMARY = "208.67.222.222"
        const val SECONDARY = "208.67.220.220"
    }

    /** Quad9 – 9.9.9.9 */
    object Quad9 : DnsServer() {
        const val PRIMARY = "9.9.9.9"
    }

    /** A user-specified DNS server IP address. */
    data class Custom(val address: String) : DnsServer()

    companion object {
        /** Built lazily to avoid JVM class-initialization cycles between the sealed parent and objects. */
        val presets: List<DnsServer>
            get() = listOf(System(), Google, Cloudflare, OpenDns, Quad9)
    }
}
