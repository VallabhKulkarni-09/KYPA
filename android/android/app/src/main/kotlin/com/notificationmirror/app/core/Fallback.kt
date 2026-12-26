package com.notificationmirror.app.core

/** Tries [candidates] in order and stops at the first one [open] accepts. */
fun <T> openFirst(candidates: List<T>, open: (T) -> Boolean): Boolean = candidates.any(open)
