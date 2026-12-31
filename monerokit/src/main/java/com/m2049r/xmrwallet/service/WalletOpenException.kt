package com.m2049r.xmrwallet.service

/** The wallet did not open, and nothing proves that its files are damaged: they must be kept. */
class WalletOpenException(message: String?) : RuntimeException(message)
