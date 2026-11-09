# Apple Pay - App

This page lists what to prepare before integrating Apple Pay in your iOS app with the HiPay Mobile
SDK: your Apple Developer account, your certificate and your HiPay account. The integration itself is
in the [Apple Pay reference](../reference/apple-pay.md).

Apple Pay is available on iOS only. On Android, the Apple Pay button of the Compose Multiplatform SDK
renders nothing, so the same shared code runs on both platforms.

## Which certificate

An app always uses **your own** Apple Pay Payment Processing certificate. The HiPay certificate covers
websites only.

| Integration | HiPay certificate | Your own certificate |
|---|---|---|
| Web only | Yes | Yes |
| App only | No | Yes |
| App and web | No | Yes |

The web integration is described in [Apple Pay - Web](https://docs.hipay.com/apple-pay-web).

## 1. Create your Merchant IDs

In your Apple Developer account, under *Certificates, Identifiers & Profiles*, *Identifiers*, create
a Merchant ID in reverse-domain form, for example `merchant.com.yourcompany`. Create one for
production and one for staging.

## 2. Create the Payment Processing certificate

For each Merchant ID, create an Apple Pay Payment Processing certificate: create a certificate
signing request following Apple's instructions, upload it, download the `.cer` file and add it to your
Keychain.

Export it from Keychain as a `.p12` file protected by a strong password. Keep this password: your app
passes it to the SDK, and it is the only Apple Pay secret your app carries.

## 3. Enable Apple Pay in your app

On your App ID, enable the *Apple Pay Payment Processing* capability and attach your Merchant IDs.
Then regenerate your provisioning profiles: without this step, the entitlement is missing at runtime
and the Apple Pay sheet never opens.

## 4. Send the certificate to HiPay

Email the `.p12` file and its password to [support@hipay.com](mailto:support@hipay.com). HiPay uses
your certificate to decrypt the payment data your app produces.

## 5. Configure your HiPay account

Your certificate is installed on a HiPay account:

- **Your main account**, if your certificate is the one configured on it: the app uses your usual
  credentials and signature passphrase. Apple Pay adds no passphrase.
- **A dedicated Apple Pay account**, if your main account uses the HiPay certificate for Apple Pay on
  the web. The dedicated account holds your own certificate, and the app passes its username to the
  SDK.

The HiPay teams then activate Apple Pay on the account in the HiPay Console. No payment goes through
before this activation: wait for their confirmation before testing.

## Renew the certificate

The Payment Processing certificate expires after **25 months**. When it expires, Apple Pay stops
working in your app. Renew it in this order:

1. About two months before it expires, create a new certificate for the same Merchant ID.
2. Export it as a `.p12` file **with the same password** as the current one. The password is in your
   app: a new password requires a new version of your app.
3. Send it to HiPay and wait for the confirmation that it is installed.
4. Activate the new certificate in your Apple Developer account. Apple encrypts payments for the
   active certificate, so activating it before HiPay has installed it makes payments fail.
5. Test a payment in staging, then in production.
6. Revoke the old certificate.

!!! tip
    Contact your Technical Account Manager at least one month before the expiry date to plan the
    renewal.
