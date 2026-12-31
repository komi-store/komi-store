package zed.rainxch.devprofile.domain.repository

import zed.rainxch.devprofile.domain.model.ContributionCalendar
import zed.rainxch.devprofile.domain.model.DeveloperProfile
import zed.rainxch.devprofile.domain.model.DeveloperRepositories

interface DeveloperProfileRepository {
    suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile>

    suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories>

    suspend fun getContributionCalendar(username: String): Result<ContributionCalendar>
}
