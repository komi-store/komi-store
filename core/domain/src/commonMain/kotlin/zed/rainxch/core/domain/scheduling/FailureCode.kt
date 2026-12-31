package zed.rainxch.core.domain.scheduling

enum class FailureCode(
    val wireName: String,
) {
    AuthRequired("authRequired"),
    CooldownActive("cooldownActive"),
    TargetNotFound("targetNotFound"),
    AssetExpired("assetExpired"),
    MirrorFailed("mirrorFailed"),
    ChecksumMismatch("checksumMismatch"),
    NetworkUnreachable("networkUnreachable"),
    ResourceStuck("resourceStuck"),
    InsufficientStorage("insufficientStorage"),
    Unexpected("unexpected"),
}
