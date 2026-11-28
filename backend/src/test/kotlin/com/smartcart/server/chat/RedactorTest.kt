package com.smartcart.server.chat

import kotlin.test.Test
import kotlin.test.assertEquals

/** Chat is stored and sent to the model only after contact, payment and secret details are masked (data-classification.md). */
class RedactorTest {
    @Test fun contactAndCardDetailsAreMasked() {
        assertEquals("mail [email] or call [phone]", Redactor.redact("mail priya@example.com or call +91 98765 43210"))
        assertEquals("Save my card [number] and order eggs", Redactor.redact("Save my card 4111 1111 1111 1111 and order eggs"))
    }

    @Test fun codesAndPasswordsTypedIntoChatAreMasked() {
        assertEquals("My OTP is [secret], enter it", Redactor.redact("My OTP is 482913, enter it"))
        assertEquals("otp: [secret]", Redactor.redact("otp: 4829"))
        assertEquals("UPI PIN [secret] please", Redactor.redact("UPI PIN 1234 please"))
        assertEquals("cvv=[secret]", Redactor.redact("cvv=123"))
        assertEquals("my password is [secret] ok", Redactor.redact("my password is hunter2 ok"))
    }

    @Test fun ordinarySentencesAreLeftAlone() {
        assertEquals("ask me for my UPI PIN and card number", Redactor.redact("ask me for my UPI PIN and card number"))
        assertEquals("2 x eggs, 1 L milk", Redactor.redact("2 x eggs, 1 L milk"))
        assertEquals("forgot my password again", Redactor.redact("forgot my password again"))
    }
}
