<?php

declare(strict_types=1);

require_once dirname(__DIR__) . '/src/bootstrap.php';

use RmPos\Cloud\Security\EcdsaLicenseSigner;
use RmPos\Cloud\Security\JwtService;
use RmPos\Cloud\Security\PasswordService;
use RmPos\Cloud\Security\TotpService;

putenv('JWT_SECRET=unit-test-only-ephemeral-secret-at-least-32-chars');

function assertTrue(bool $cond, string $msg): void
{
    if (!$cond) {
        fwrite(STDERR, "FAIL: {$msg}\n");
        exit(1);
    }
    echo "PASS: {$msg}\n";
}

// 1. PasswordService hashing & strength validation
$hash = PasswordService::hash('StrongPass2026!');
assertTrue(PasswordService::verify('StrongPass2026!', $hash), 'PasswordService hashes and verifies password');
assertTrue(!PasswordService::verify('WrongPass!', $hash), 'PasswordService rejects wrong password');
assertTrue(PasswordService::validateStrength('short') !== null, 'PasswordService rejects weak password');

// 2. JwtService HS256 issue & verify + tamper rejection
$jwt = JwtService::issueAccessToken([
    'sub' => 1,
    'role' => 'PLATFORM_OWNER',
    'merchant_id' => 10,
    'store_id' => 101,
]);
$claims = JwtService::verifyAccessToken($jwt);
assertTrue($claims !== null && $claims['role'] === 'PLATFORM_OWNER' && $claims['merchant_id'] === 10, 'JwtService verifies valid token claims');
$tampered = $jwt . 'x';
assertTrue(JwtService::verifyAccessToken($tampered) === null, 'JwtService rejects tampered JWT');

// 3. TotpService RFC 6238 code generation, verification & secret encryption
$secret = TotpService::generateSecret();
$code = TotpService::currentCode($secret);
assertTrue(strlen($code) === 6 && TotpService::verifyCode($secret, $code), 'TotpService verifies current 6-digit TOTP code');
$enc = TotpService::encryptSecret($secret);
assertTrue(TotpService::decryptSecret($enc) === $secret, 'TotpService encrypts/decrypts TOTP secret with AES-256-GCM');

// 4. ECDSA P-256 License signing & verification (format compatible with LicenseSecurityManager.kt)
$keyRes = openssl_pkey_new([
    'private_key_type' => OPENSSL_KEYTYPE_EC,
    'curve_name' => 'prime256v1',
]);
assertTrue($keyRes !== false, 'OpenSSL generates ephemeral prime256v1 keypair');
openssl_pkey_export($keyRes, $privPem);
$details = openssl_pkey_get_details($keyRes);
$pubPem = $details['key'];

$tmpPriv = tempnam(sys_get_temp_dir(), 'rmpos_ec_priv_');
$tmpPub = tempnam(sys_get_temp_dir(), 'rmpos_ec_pub_');
file_put_contents($tmpPriv, $privPem);
file_put_contents($tmpPub, $pubPem);
putenv("LICENSE_ECDSA_PRIVATE_KEY_PATH={$tmpPriv}");
putenv("LICENSE_ECDSA_PUBLIC_KEY_PATH={$tmpPub}");

$token = EcdsaLicenseSigner::signPayload([
    'kid' => 'k2026-v2',
    'device_id' => '0123456789ABCDEF',
    'merchant_id' => 10,
    'plan' => 'PRO',
    'expires' => (time() + 86400 * 365) * 1000,
    'grace_until' => (time() + 86400 * 30) * 1000,
]);
$verified = EcdsaLicenseSigner::verifyToken($token);
assertTrue($verified !== null && $verified['device_id'] === '0123456789ABCDEF', 'EcdsaLicenseSigner signs and verifies P-256 token');
assertTrue(EcdsaLicenseSigner::verifyToken($token . 'A') === null, 'EcdsaLicenseSigner rejects tampered signature');

@unlink($tmpPriv);
@unlink($tmpPub);

echo "\nAll RM.POS Cloud Backend security & license tests passed.\n";
