package com.tailorshop.counter
import org.junit.Assert.assertEquals
import org.junit.Test
class UnpaidWarningTest {
 @Test fun backgroundChangesWithCurrentReceiptAndClearsAfterIt() {
  assertEquals(0xff3c000c.toInt(),PaymentWarning.background(Pay.DUE,true,false))
  assertEquals(0xff000000.toInt(),PaymentWarning.background(Pay.PAID,true,false))
  assertEquals(0xff000000.toInt(),PaymentWarning.background(Pay.ACCOUNT,true,false))
  assertEquals(0xff000000.toInt(),PaymentWarning.background(null,false,false))
  assertEquals(0xff0c283e.toInt(),PaymentWarning.background(null,false,true))
  assertEquals(16,PaymentWarning.styleBit(Pay.DUE));assertEquals(0,PaymentWarning.styleBit(Pay.PAID))
 }

 @Test fun explicitUnpaidNeverMatchesPaidSubstring() {
  for (raw in listOf("Unpaid", "NOT PAID", "not-paid", "not_paid", "Not paid by card", "Balance due", "Cash + Due", "Не оплачено", "Неоплачено")) assertEquals(raw, Pay.DUE, Lookup.payOf(raw))
 }
 @Test fun paidStoreAndUnknownRemainDistinct() {
  for (raw in listOf("Card", "Cash", "Zelle", "Paid", "Cash + Card")) assertEquals(raw, Pay.PAID, Lookup.payOf(raw))
  assertEquals(Pay.ACCOUNT,Lookup.payOf("Account")); assertEquals(Pay.UNKNOWN,Lookup.payOf(""));assertEquals(Pay.UNKNOWN,Lookup.payOf("unknown"))
 }
 @Test fun unknownPartialBalanceIsNeverInvented() {
  assertEquals("",Lookup.dueOf("Unpaid", "$80.00"));assertEquals("",Lookup.dueOf("Cash + Due", "$80.00"))
 }
}
