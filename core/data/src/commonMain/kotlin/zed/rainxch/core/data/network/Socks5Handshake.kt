package zed.rainxch.core.data.network

// Pure RFC 1928 / RFC 1929 SOCKS5 wire codec for instance-isolated proxy authentication.
internal object Socks5Handshake {
    enum class SelectedMethod {
        NoAuth,
        UsernamePassword,
        Rejected,
    }

    sealed interface ConnectReply {
        data class FixedTrailing(
            val bytesToRead: Int,
        ) : ConnectReply

        data object DomainPrefixed : ConnectReply

        data class Error(
            val code: Int,
        ) : ConnectReply
    }

    fun buildGreeting(hasCredentials: Boolean): ByteArray =
        if (hasCredentials) {
            byteArrayOf(VERSION_5, TWO_METHODS, METHOD_NO_AUTH, METHOD_USER_PASS)
        } else {
            byteArrayOf(VERSION_5, ONE_METHOD, METHOD_NO_AUTH)
        }

    fun parseMethodSelection(
        version: Byte,
        method: Byte,
    ): SelectedMethod =
        when {
            version != VERSION_5 -> SelectedMethod.Rejected
            method == METHOD_NO_AUTH -> SelectedMethod.NoAuth
            method == METHOD_USER_PASS -> SelectedMethod.UsernamePassword
            else -> SelectedMethod.Rejected
        }

    fun buildUserPassAuth(
        username: String,
        password: String,
    ): ByteArray {
        val userBytes = username.encodeToByteArray()
        val passBytes = password.encodeToByteArray()
        require(userBytes.size <= MAX_FIELD_BYTES) { "SOCKS5 username exceeds 255 UTF-8 bytes" }
        require(passBytes.size <= MAX_FIELD_BYTES) { "SOCKS5 password exceeds 255 UTF-8 bytes" }
        val frame = ByteArray(AUTH_HEADER_BYTES + userBytes.size + passBytes.size)
        frame[0] = AUTH_VERSION_1
        frame[1] = userBytes.size.toByte()
        userBytes.copyInto(frame, destinationOffset = 2)
        val passLenIndex = 2 + userBytes.size
        frame[passLenIndex] = passBytes.size.toByte()
        passBytes.copyInto(frame, destinationOffset = passLenIndex + 1)
        return frame
    }

    fun isAuthAccepted(
        version: Byte,
        status: Byte,
    ): Boolean = version == AUTH_VERSION_1 && status == STATUS_OK

    fun buildConnectRequest(
        host: String,
        port: Int,
    ): ByteArray {
        require(port in MIN_PORT..MAX_PORT) { "Invalid target port: $port" }
        val portHigh = ((port ushr PORT_HIGH_SHIFT) and BYTE_MASK).toByte()
        val portLow = (port and BYTE_MASK).toByte()
        val ipv4 = parseIpv4OrNull(host)
        val ipv6 = if (ipv4 == null) parseIpv6OrNull(host) else null
        return when {
            ipv4 != null -> buildIpv4ConnectFrame(ipv4, portHigh, portLow)
            ipv6 != null -> buildIpv6ConnectFrame(ipv6, portHigh, portLow)
            else -> buildDomainConnectFrame(host, portHigh, portLow)
        }
    }

    fun parseConnectReplyHeader(
        version: Byte,
        replyCode: Byte,
        addressType: Byte,
    ): ConnectReply =
        when {
            version != VERSION_5 -> ConnectReply.Error(INVALID_VERSION_CODE)
            replyCode != STATUS_OK -> ConnectReply.Error(replyCode.toInt() and BYTE_MASK)
            addressType == ATYP_IPV4 -> ConnectReply.FixedTrailing(IPV4_AND_PORT_BYTES)
            addressType == ATYP_IPV6 -> ConnectReply.FixedTrailing(IPV6_AND_PORT_BYTES)
            addressType == ATYP_DOMAIN -> ConnectReply.DomainPrefixed
            else -> ConnectReply.Error(INVALID_ATYP_CODE)
        }

    private fun parseIpv4OrNull(host: String): ByteArray? {
        val parts = host.split('.')
        val octets =
            if (parts.size == IPV4_OCTETS) {
                parts.mapNotNull { it.toIntOrNull()?.takeIf { value -> value in 0..MAX_FIELD_BYTES } }
            } else {
                emptyList()
            }
        return if (octets.size == IPV4_OCTETS) {
            ByteArray(IPV4_OCTETS) { octets[it].toByte() }
        } else {
            null
        }
    }

    const val VERSION_5: Byte = 0x05
    const val METHOD_NO_AUTH: Byte = 0x00
    const val METHOD_USER_PASS: Byte = 0x02
    const val AUTH_VERSION_1: Byte = 0x01
    const val STATUS_OK: Byte = 0x00
    const val CMD_CONNECT: Byte = 0x01
    const val ATYP_IPV4: Byte = 0x01
    const val ATYP_DOMAIN: Byte = 0x03
    const val ATYP_IPV6: Byte = 0x04

    private const val ONE_METHOD: Byte = 0x01
    private const val TWO_METHODS: Byte = 0x02
    private const val AUTH_HEADER_BYTES = 3
    private const val IPV4_OCTETS = 4
    private const val IPV4_AND_PORT_BYTES = 6
    private const val IPV6_AND_PORT_BYTES = 18
    private const val MAX_FIELD_BYTES = 255
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65_535
    private const val PORT_HIGH_SHIFT = 8
    private const val BYTE_MASK = 0xFF
    private const val INVALID_VERSION_CODE = -1
    private const val INVALID_ATYP_CODE = -2
}

private const val RESERVED_ZERO_BYTE: Byte = 0x00
private const val CONNECT_DOMAIN_OVERHEAD = 7
private const val CONNECT_IPV6_FRAME_BYTES = 22
private const val IPV6_DATA_OFFSET = 4
private const val IPV6_BYTES = 16
private const val DOMAIN_DATA_OFFSET = 5
private const val FRAME_ATYP_INDEX = 3
private const val FRAME_DOMAIN_LEN_INDEX = 4
private const val IPV4_LAST_OCTET_INDEX = 3
private const val MAX_DOMAIN_BYTES = 255
private const val IPV6_HEX_RADIX = 16
private const val IPV6_GROUPS = 8
private const val IPV6_MAX_HEX_LEN = 4
private const val IPV6_TOTAL_BYTES = 16
private const val IPV4_MAPPED_LAST_INDEX = 3
private const val BYTE_SHIFT = 8
private const val BYTE_MASK_INT = 0xFF

private fun buildIpv4ConnectFrame(
    ipv4: ByteArray,
    portHigh: Byte,
    portLow: Byte,
): ByteArray =
    byteArrayOf(
        Socks5Handshake.VERSION_5,
        Socks5Handshake.CMD_CONNECT,
        RESERVED_ZERO_BYTE,
        Socks5Handshake.ATYP_IPV4,
        ipv4[0],
        ipv4[1],
        ipv4[2],
        ipv4[IPV4_LAST_OCTET_INDEX],
        portHigh,
        portLow,
    )

private fun buildIpv6ConnectFrame(
    ipv6: ByteArray,
    portHigh: Byte,
    portLow: Byte,
): ByteArray {
    val frame = ByteArray(CONNECT_IPV6_FRAME_BYTES)
    frame[0] = Socks5Handshake.VERSION_5
    frame[1] = Socks5Handshake.CMD_CONNECT
    frame[2] = RESERVED_ZERO_BYTE
    frame[FRAME_ATYP_INDEX] = Socks5Handshake.ATYP_IPV6
    ipv6.copyInto(frame, destinationOffset = IPV6_DATA_OFFSET)
    frame[IPV6_DATA_OFFSET + IPV6_BYTES] = portHigh
    frame[IPV6_DATA_OFFSET + IPV6_BYTES + 1] = portLow
    return frame
}

private fun buildDomainConnectFrame(
    host: String,
    portHigh: Byte,
    portLow: Byte,
): ByteArray {
    val hostBytes = host.encodeToByteArray()
    require(hostBytes.isNotEmpty() && hostBytes.size <= MAX_DOMAIN_BYTES) {
        "SOCKS5 domain length invalid: ${hostBytes.size}"
    }
    val frame = ByteArray(CONNECT_DOMAIN_OVERHEAD + hostBytes.size)
    frame[0] = Socks5Handshake.VERSION_5
    frame[1] = Socks5Handshake.CMD_CONNECT
    frame[2] = RESERVED_ZERO_BYTE
    frame[FRAME_ATYP_INDEX] = Socks5Handshake.ATYP_DOMAIN
    frame[FRAME_DOMAIN_LEN_INDEX] = hostBytes.size.toByte()
    hostBytes.copyInto(frame, destinationOffset = DOMAIN_DATA_OFFSET)
    frame[DOMAIN_DATA_OFFSET + hostBytes.size] = portHigh
    frame[DOMAIN_DATA_OFFSET + hostBytes.size + 1] = portLow
    return frame
}

private fun parseIpv6OrNull(rawHost: String): ByteArray? =
    unwrapIpv6Candidate(rawHost)
        ?.let(::expandIpv4MappedTail)
        ?.let(::parseExpandedIpv6Groups)
        ?.let(::encodeIpv6Groups)

private fun parseExpandedIpv6Groups(expanded: String): List<Int>? {
    val halves = expanded.split("::")
    return when (halves.size) {
        1 -> parseHexGroups(halves[0])?.takeIf { it.size == IPV6_GROUPS }
        2 -> assembleCompressedIpv6Groups(halves[0], halves[1])
        else -> null
    }
}

private fun unwrapIpv6Candidate(rawHost: String): String? {
    val trimmed = rawHost.trim()
    val withoutBrackets =
        when {
            trimmed.startsWith('[') && trimmed.endsWith(']') -> trimmed.substring(1, trimmed.length - 1)
            trimmed.startsWith('[') || trimmed.endsWith(']') -> null
            else -> trimmed
        }
    return withoutBrackets
        ?.substringBefore('%')
        ?.takeIf { it.isNotEmpty() && ':' in it }
}

private fun expandIpv4MappedTail(address: String): String? =
    if ('.' !in address) {
        address
    } else {
        val lastColon = address.lastIndexOf(':')
        val ipv4Part = if (lastColon >= 0) address.substring(lastColon + 1) else ""
        val octets = ipv4Part.split('.').mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..BYTE_MASK_INT } }
        if (octets.size == IPV4_MAPPED_LAST_INDEX + 1) {
            val highWord = (octets[0] shl BYTE_SHIFT) or octets[1]
            val lowWord = (octets[2] shl BYTE_SHIFT) or octets[IPV4_MAPPED_LAST_INDEX]
            "${address.substring(0, lastColon + 1)}${highWord.toString(IPV6_HEX_RADIX)}:${lowWord.toString(IPV6_HEX_RADIX)}"
        } else {
            null
        }
    }

private fun parseHexGroups(segment: String): List<Int>? {
    if (segment.isEmpty()) return emptyList()
    val parts = segment.split(':')
    val parsed =
        parts.mapNotNull { part ->
            if (part.length in 1..IPV6_MAX_HEX_LEN) part.toIntOrNull(IPV6_HEX_RADIX) else null
        }
    return if (parsed.size == parts.size) parsed else null
}

private fun assembleCompressedIpv6Groups(
    leftSegment: String,
    rightSegment: String,
): List<Int>? {
    val left = parseHexGroups(leftSegment)
    val right = parseHexGroups(rightSegment)
    val zeroCount = if (left != null && right != null) IPV6_GROUPS - left.size - right.size else 0
    return if (left != null && right != null && zeroCount >= 1) {
        left + List(zeroCount) { 0 } + right
    } else {
        null
    }
}

private fun encodeIpv6Groups(groups: List<Int>): ByteArray {
    val bytes = ByteArray(IPV6_TOTAL_BYTES)
    for (index in 0 until IPV6_GROUPS) {
        val word = groups[index]
        bytes[index * 2] = ((word ushr BYTE_SHIFT) and BYTE_MASK_INT).toByte()
        bytes[index * 2 + 1] = (word and BYTE_MASK_INT).toByte()
    }
    return bytes
}
