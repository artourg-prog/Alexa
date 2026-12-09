package com.tailorshop.counter

/** Visual state follows the current receipt, never a previously shown one. */
object PaymentWarning {
 const val DUE_BACKGROUND: Int = -12845044 // opaque dark red #3c000c
 fun background(pay: Pay?, presenting: Boolean, engaged: Boolean): Int = when {
  pay == Pay.DUE -> DUE_BACKGROUND
  presenting || !engaged -> -16777216 // black
  else -> -15980482 // #0c283e, existing listening background
 }
 fun styleBit(pay: Pay?): Int = if (pay == Pay.DUE) 16 else 0
}
