package zed.rainxch.core.data.scheduling

// Supplied by the adapter that will actually send the request, never derived from the repo host.
// The host, credential group, traffic class and source are the buckets one attempt is admitted
// against; a redirect or a mirror switch is a new attempt with its own egress.
data class NetworkEgress(
    val host: String,
    val credentialGroup: String,
    val trafficClass: NetworkTrafficClass,
    val source: NetworkSource,
    val sourceKey: String = host,
)
