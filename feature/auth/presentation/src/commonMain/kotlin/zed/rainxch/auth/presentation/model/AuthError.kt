package zed.rainxch.auth.presentation.model

enum class AuthError {
    Unreachable,
    RateLimited,
    Denied,
    CodeExpired,
    SignInExpired,
    BrowserUnavailable,
    Unknown,
}
