package dev.jdtech.jellyfin

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

internal object TvLauncherHelper {
    private const val HOME_ALIAS_CLASS = "dev.jdtech.jellyfin.HomeLauncherAlias"

    fun launcherAliasComponent(context: Context): ComponentName =
        ComponentName(context.packageName, HOME_ALIAS_CLASS)

    fun isHomeAliasEnabled(context: Context): Boolean {
        return runCatching {
                context.packageManager.getComponentEnabledSetting(launcherAliasComponent(context)) ==
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            .getOrDefault(false)
    }

    fun setHomeAliasEnabled(context: Context, enabled: Boolean): Boolean {
        return runCatching {
                context.packageManager.setComponentEnabledSetting(
                    launcherAliasComponent(context),
                    if (enabled) {
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    } else {
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    },
                    PackageManager.DONT_KILL_APP,
                )
                true
            }
            .getOrDefault(false)
    }

    fun isDefaultHomeLauncher(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleHeld =
                runCatching {
                        val roleManager = context.getSystemService(RoleManager::class.java)
                        if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_HOME)) {
                            return roleManager.isRoleHeld(RoleManager.ROLE_HOME)
                        }
                        false
                    }
                    .getOrDefault(false)
            if (roleHeld) return true
        }
        val homeIntent =
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        val resolvedPkg =
            runCatching {
                    context.packageManager
                        .resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                        ?.activityInfo
                        ?.packageName
                }
                .getOrNull()
        return resolvedPkg == context.packageName
    }

    fun buildRequestHomeRoleIntent(context: Context): Intent? {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleIntent =
                runCatching {
                        val roleManager = context.getSystemService(RoleManager::class.java)
                        if (
                            roleManager != null &&
                                roleManager.isRoleAvailable(RoleManager.ROLE_HOME) &&
                                !roleManager.isRoleHeld(RoleManager.ROLE_HOME)
                        ) {
                            roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME)
                        } else {
                            null
                        }
                    }
                    .getOrNull()
            if (roleIntent != null && pm.resolveActivity(roleIntent, 0) != null) {
                return roleIntent
            }
        }
        val homeSettings = Intent(Settings.ACTION_HOME_SETTINGS)
        if (pm.resolveActivity(homeSettings, 0) != null) {
            return homeSettings
        }
        val defaultApps = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        if (pm.resolveActivity(defaultApps, 0) != null) {
            return defaultApps
        }
        return null
    }
}

