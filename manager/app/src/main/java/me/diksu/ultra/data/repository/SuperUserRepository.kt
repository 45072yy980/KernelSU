package me.diksu.ultra.data.repository

import me.diksu.ultra.Natives
import me.diksu.ultra.data.model.AppInfo
import me.diksu.ultra.data.model.AppList

interface SuperUserRepository {
    suspend fun getAppList(): Result<AppList>
    suspend fun refreshProfiles(currentApps: List<AppInfo>): Result<List<AppInfo>>

    /** Kernel UID policy snapshot; null when the running kernel predates the ioctl. */
    suspend fun getUidPolicySnapshot(): Natives.UidPolicySnapshot?
}
