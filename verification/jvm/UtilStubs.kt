package com.xiaozhangben.ledger.util

private var sequence = 0
fun nowIso(): String = "2026-12-01T00:00:${(sequence++ % 60).toString().padStart(2, '0')}.000Z"
fun uuid(): String = "uuid-${sequence++}"
