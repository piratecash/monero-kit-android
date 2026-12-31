package com.m2049r.xmrwallet.service

/**
 * The wallet files are proved to be damaged, or the cache is too big to load (`std::bad_alloc` in the message).
 * Any other failed open is a [WalletOpenException].
 */
class WalletCorruptedException(message: String?) : RuntimeException(message)
