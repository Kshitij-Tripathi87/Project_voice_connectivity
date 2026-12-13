package vanessa.app.approval

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import vanessa.orchestration.model.ApprovalChallenge
import vanessa.orchestration.model.ApprovalMethod
import vanessa.orchestration.model.ApprovalProof
import vanessa.orchestration.ports.ApprovalVerifier
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Challenge-bound biometric approval (Day 2, step 5).
 *
 * The user approves by signing the canonical challenge bytes with a
 * Keystore-resident EC key that requires fresh user authentication for
 * every use (BiometricPrompt CryptoObject). The resulting DER signature is
 * carried as the approval proof's assertion (`biometric-sig:<base64>`) and
 * verified against the public key. A signature over another task, another
 * digest set, or without biometric authentication cannot verify. Voice
 * transcripts and chat text can never mint a proof.
 */
object ApprovalCanonical {

    const val VERSION = "vanessa.approval.v1"

    fun bytes(taskId: String, challenge: ApprovalChallenge): ByteArray {
        val lines = listOf(
            VERSION,
            taskId,
            challenge.challengeId,
            challenge.transferDigest,
            challenge.policyDigest,
            challenge.source,
            challenge.destination,
            challenge.size.toString(),
            challenge.sha256,
            challenge.expiresAt,
        )
        return lines.joinToString("\n").toByteArray(Charsets.UTF_8)
    }
}

/** Pure signature verification (JVM-testable, no Android APIs). */
object ApprovalSignatureVerifier {

    const val ASSERTION_PREFIX = "biometric-sig:"

    fun newAssertion(signatureBytes: ByteArray): String =
        ASSERTION_PREFIX + Base64.getEncoder().encodeToString(signatureBytes)

    fun verify(
        publicKey: PublicKey?,
        taskId: String,
        challenge: ApprovalChallenge,
        proof: ApprovalProof,
    ): Boolean {
        if (publicKey == null) return false
        if (proof.method != ApprovalMethod.SYSTEM_BIOMETRIC) return false
        if (!proof.assertionId.startsWith(ASSERTION_PREFIX)) return false
        val signatureBytes = try {
            Base64.getDecoder().decode(proof.assertionId.removePrefix(ASSERTION_PREFIX))
        } catch (e: IllegalArgumentException) {
            return false
        }
        return try {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(ApprovalCanonical.bytes(taskId, challenge))
            verifier.verify(signatureBytes)
        } catch (e: Exception) {
            false
        }
    }
}

/** Orchestrator-side verifier backed by the Keystore public key. */
class BiometricApprovalVerifier(
    private val publicKeyProvider: () -> PublicKey?,
) : ApprovalVerifier {
    override fun verify(taskId: String, challenge: ApprovalChallenge, proof: ApprovalProof): Boolean =
        ApprovalSignatureVerifier.verify(publicKeyProvider(), taskId, challenge, proof)
}

/**
 * Android Keystore EC signing key requiring per-use biometric authentication.
 * The private key is non-exportable; creation requires the user to enroll
 * biometrics first (availability checked by the UI).
 */
object AndroidApprovalKeys {

    const val ALIAS = "vanessa_approval_key_v1"

    fun ensureKeyPair(): java.security.KeyPair {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let { entry ->
            val cert = entry.certificate ?: return@let null
            return java.security.KeyPair(cert.publicKey, entry.privateKey)
        }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
                .build(),
        )
        return generator.generateKeyPair()
    }

    fun publicKey(): PublicKey? = try {
        ensureKeyPair().public
    } catch (e: Exception) {
        null
    }

    /** Init a signer for BiometricPrompt; sign() only after prompt success. */
    fun newSigner(): Signature {
        val keyPair = ensureKeyPair()
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        return signature
    }
}

object BiometricAvailability {
    fun canAuthenticate(context: Context): Boolean =
        BiometricManager.from(context)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
}
