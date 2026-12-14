# Keep the Bouncy Castle ML-DSA-65 API that core's HybridSigner and HybridPublicKey call. ShadedClosureShrinkTask
# runs this in shrink-only mode (-dontobfuscate -dontoptimize), so the kept classes keep their original names and
# Bouncy Castle's cryptographic math is left untouched.
-keep class org.bouncycastle.crypto.params.MLDSAParameters {
    public static final org.bouncycastle.crypto.params.MLDSAParameters ml_dsa_65;
}
-keep class org.bouncycastle.crypto.params.MLDSAPublicKeyParameters {
    public <init>(org.bouncycastle.crypto.params.MLDSAParameters, byte[]);
    public byte[] getEncoded();
}
-keep class org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters {
    public <init>(org.bouncycastle.crypto.params.MLDSAParameters, byte[]);
    public org.bouncycastle.crypto.params.MLDSAPublicKeyParameters getPublicKeyParameters();
}
-keep class org.bouncycastle.crypto.params.ParametersWithRandom {
    public <init>(org.bouncycastle.crypto.CipherParameters, java.security.SecureRandom);
}
-keep class org.bouncycastle.crypto.signers.MLDSASigner {
    public <init>();
    public void init(boolean, org.bouncycastle.crypto.CipherParameters);
    public void update(byte[], int, int);
    public byte[] generateSignature();
    public boolean verifySignature(byte[]);
}
