package com.voxapps.ipc

import android.content.Intent

/**
 * An intent for a broadcast to one app of the family. Everything that goes out on this bus starts
 * from it.
 *
 * A stopped app — force-stopped, or installed and never opened — receives no broadcast at all
 * without [Intent.FLAG_INCLUDE_STOPPED_PACKAGES], no matter that the package targets it, and the
 * sender learns nothing of it: the app looks like one that is slow to answer. With the flag Android
 * starts the app and its receiver runs.
 */
fun voxBroadcast(action: String, packageName: String): Intent =
    Intent(action).setPackage(packageName).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
