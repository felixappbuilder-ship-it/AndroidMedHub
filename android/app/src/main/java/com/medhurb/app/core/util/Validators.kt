package com.medhurb.app.core.util

import android.util.Patterns

/**
 * Native Kotlin replacement for scripts/validation.js and utils.js validation helpers.
 *
 * Uses Android's built-in Patterns.EMAIL_ADDRESS alongside MedVix's exact
 * Kenyan phone, M-Pesa, KRA PIN, Kenyan ID, and password strength rules.
 */
object Validators {

    private val NON_DIGIT_REGEX = Regex("\\D")
    private val NAME_REGEX = Regex("^[A-Za-z\\s\\-']+$")
    private val KRA_PIN_REGEX = Regex("^[A-Za-z0-9]{11}$")
    private val MPESA_CODE_REGEX = Regex("^[A-Za-z0-9]{10,12}$")

    // ==================== EMAIL ====================

    fun validateEmail(email: String?): Boolean {
        if (email.isNullOrBlank()) return false
        return Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()
    }

    // ==================== KENYAN PHONE & M-PESA ====================

    /**
     * Validates Kenyan phone formats:
     * 0712345678, 0112345678, 712345678, 112345678, 254712345678, 254112345678, +254...
     */
    fun validatePhone(phone: String?): Boolean {
        return formatKenyanPhone(phone) != null
    }

    /**
     * Normalizes valid Kenyan phone numbers to canonical 12-digit 254XXXXXXXXX format,
     * or returns null if invalid.
     */
    fun formatKenyanPhone(phone: String?): String? {
        if (phone.isNullOrBlank()) return null
        val digits = phone.replace(NON_DIGIT_REGEX, "")

        return when {
            digits.length == 10 && digits.startsWith("07") -> "254${digits.substring(1)}"
            digits.length == 10 && digits.startsWith("01") -> "254${digits.substring(1)}"
            digits.length == 9 && digits.startsWith("7") -> "254$digits"
            digits.length == 9 && digits.startsWith("1") -> "254$digits"
            digits.length == 12 && (digits.startsWith("2547") || digits.startsWith("2541")) -> digits
            else -> null
        }
    }

    fun validateMPesaNumber(phone: String?): Boolean {
        val formatted = formatKenyanPhone(phone) ?: return false
        return formatted.startsWith("2547") || formatted.startsWith("2541")
    }

    fun validateMPesaCode(code: String?): Boolean {
        if (code.isNullOrBlank()) return false
        return MPESA_CODE_REGEX.matches(code.trim().uppercase())
    }

    // ==================== PASSWORD ====================

    data class PasswordValidationResult(
        val isValid: Boolean,
        val score: Int,          // 0..4 scale matching validation.js
        val feedback: String,    // "Very weak" .. "Very strong"
        val errors: List<String>
    )

    fun validatePassword(password: String?): PasswordValidationResult {
        val pwd = password.orEmpty()
        val errors = mutableListOf<String>()

        if (pwd.length < 8) {
            errors.add("Password must be at least 8 characters")
        }
        if (!pwd.any { it.isUpperCase() }) {
            errors.add("Must contain at least one uppercase letter")
        }
        if (!pwd.any { it.isLowerCase() }) {
            errors.add("Must contain at least one lowercase letter")
        }
        if (!pwd.any { it.isDigit() }) {
            errors.add("Must contain at least one number")
        }

        val score = 4 - errors.size
        val feedback = when (score) {
            0 -> "Very weak"
            1 -> "Weak"
            2 -> "Medium"
            3 -> "Strong"
            else -> "Very strong"
        }

        return PasswordValidationResult(
            isValid = errors.isEmpty(),
            score = score,
            feedback = feedback,
            errors = errors
        )
    }

    // ==================== NAME & KENYAN DOCUMENTS ====================

    fun validateName(name: String?, minLength: Int = 2): Boolean {
        if (name.isNullOrBlank()) return false
        val trimmed = name.trim()
        return trimmed.length >= minLength && NAME_REGEX.matches(trimmed)
    }

    fun validateKenyanID(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        val digits = id.replace(NON_DIGIT_REGEX, "")
        return digits.length in 7..8
    }

    fun validateKRAPin(pin: String?): Boolean {
        if (pin.isNullOrBlank()) return false
        return KRA_PIN_REGEX.matches(pin.trim().uppercase())
    }

    // ==================== CURRENCY AMOUNTS ====================

    fun validateAmount(amount: Double?, min: Double = 0.0): Boolean {
        if (amount == null || amount.isNaN() || amount.isInfinite()) return false
        return amount >= min && amount <= 150_000.0 // Safaricom M-Pesa single-txn max
    }

    fun validateKESAmount(amount: Double?): Boolean {
        return validateAmount(amount, min = 10.0) // Minimum KES 10
    }
}