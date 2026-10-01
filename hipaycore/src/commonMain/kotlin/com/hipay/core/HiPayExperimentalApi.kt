package com.hipay.core

/**
 * Marks API that is part of the integration contract but not yet stable: its shape may change in a
 * minor release, without a deprecation cycle. Opt in with `@OptIn(HiPayExperimentalApi::class)`.
 */
@RequiresOptIn(
    message = "Experimental HiPay API: it may change in a minor release without a deprecation cycle.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
public annotation class HiPayExperimentalApi
