package zed.rainxch.core.data.network

import zed.rainxch.core.data.dto.MirrorListResponse

open class MirrorApiClient(
    private val backendApiClient: BackendApiClient,
) {
    open suspend fun fetchList(): Result<MirrorListResponse> = backendApiClient.getMirrorList()
}
