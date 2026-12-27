package com.artaxer.coverage

/**
 * The mandatory launch universe: twelve distinct base coins. USDT as a quote never counts toward
 * the twelve. Aliases carry the known ticker-identity cases (e.g. TON listed as GRAM); the probe
 * reports the native token it actually matched so the identity can be confirmed on day 1.
 */
val LAUNCH_COINS: List<CoinSpec> = listOf(
    CoinSpec("BTC", "Bitcoin", listOf("BTC")),
    CoinSpec("ETH", "Ethereum", listOf("ETH")),
    CoinSpec("SOL", "Solana", listOf("SOL")),
    CoinSpec("XRP", "XRP", listOf("XRP")),
    CoinSpec("DOGE", "Dogecoin", listOf("DOGE")),
    CoinSpec("TON", "Toncoin (GRAM)", listOf("TON", "GRAM")),
    CoinSpec("TRX", "TRON", listOf("TRX")),
    CoinSpec("ADA", "Cardano", listOf("ADA")),
    CoinSpec("LTC", "Litecoin", listOf("LTC")),
    CoinSpec("UNI", "Uniswap", listOf("UNI")),
    CoinSpec("PUMP", "Pump.fun", listOf("PUMP")),
    CoinSpec("LINK", "Chainlink", listOf("LINK"))
)
