package pl.skidam.automodpack_core.protocol;

/**
 * Whether one lane is bound to the origin's identity, the one input that decides if the download secret travels.
 * {@link #BOUND}: the lane's TLS leaf is the one the session trusts (a leaf pin, an unrevoked CA chain covering the
 * origin, a DNSSEC {@code amp1} record, the player's Verify or Skip, or a {@code /head.sig} that verifies under the
 * signing pin and names this leaf); it may request every route, with the secret. {@link #UNBOUND}: TLS is up and
 * nothing above holds; it may request {@code /advertise}, {@code /head.sig}, and {@code /head}, {@code /journal} and
 * {@code /objects/*} without the secret, whose content the signing pin verifies.
 */
public enum LaneTrust {
	BOUND, UNBOUND
}
