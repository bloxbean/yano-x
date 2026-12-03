package org.yanoproject.x.ed25519.differential;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs a candidate Ed25519 verifier against {@link Ed25519DualProfile} over {@link Ed25519Corpus} and counts every
 * disagreement. It also counts the inputs the JDK's verifier alone rejects while the candidate accepts (the
 * strictness the SunEC pass added; none) and the reverse (what the candidate's checks add over the JDK's). The counts
 * depend only on the inputs, not on the order the parallel checks finish in.
 */
public final class Ed25519Differential {
    /** The production verifier under test. */
    @FunctionalInterface
    public interface Verifier {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey);
    }

    /** What one run found; {@code disagreements} holds at most 20 examples of {@code disagreementCount}. */
    public record Report(long cases, long referenceAccepted, long candidateAccepted, long libsodiumMismatches,
                         long onlySunEcRejects, long onlyCandidateRejects, long disagreementCount,
                         List<String> disagreements, Map<String, long[]> byCategory) {
        @Override
        public String toString() {
            StringBuilder out = new StringBuilder();
            out.append(String.format("cases=%d referenceAccepted=%d candidateAccepted=%d disagreements=%d"
                            + " libsodiumMismatches=%d onlySunEcRejects=%d onlyCandidateRejects=%d%n", cases,
                    referenceAccepted, candidateAccepted, disagreementCount, libsodiumMismatches, onlySunEcRejects,
                    onlyCandidateRejects));
            byCategory.forEach((category, counts) -> out.append(String.format("  %-40s cases=%d accepted=%d%n",
                    category, counts[0], counts[1])));
            disagreements.forEach(example -> out.append("  DISAGREE ").append(example).append('\n'));
            return out.toString();
        }
    }

    private final Verifier candidate;
    private final LongAdder cases = new LongAdder();
    private final LongAdder referenceAccepted = new LongAdder();
    private final LongAdder candidateAccepted = new LongAdder();
    private final LongAdder libsodiumMismatches = new LongAdder();
    private final LongAdder onlySunEcRejects = new LongAdder();
    private final LongAdder onlyCandidateRejects = new LongAdder();
    private final LongAdder disagreementCount = new LongAdder();
    private final List<String> disagreements = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, LongAdder[]> byCategory = new ConcurrentHashMap<>();

    public Ed25519Differential(Verifier candidate) {
        this.candidate = candidate;
    }

    /** Checks one case; safe to call from several threads. */
    public void check(Ed25519Corpus.Case c) {
        boolean reference = Ed25519DualProfile.verify(c.signature(), c.message(), c.key());
        boolean actual = candidate.verify(c.signature(), c.message(), c.key());
        boolean sunEc = Ed25519DualProfile.sunEcAlone(c.signature(), c.message(), c.key());
        cases.increment();
        if (!sunEc && actual) onlySunEcRejects.increment();
        if (sunEc && !actual) onlyCandidateRejects.increment();
        if (reference) referenceAccepted.increment();
        if (actual) candidateAccepted.increment();
        if (reference != actual) {
            disagreementCount.increment();
            synchronized (disagreements) {
                if (disagreements.size() < 20) {
                    disagreements.add(c + " reference=" + reference + " candidate=" + actual);
                }
            }
        }
        if (!c.libsodium().isEmpty() && actual != c.libsodium().equals("1")) libsodiumMismatches.increment();
        String category = c.category().contains("/") && !c.libsodium().isEmpty()
                ? c.category().substring(0, c.category().indexOf('/')) + "/" + group(c.category())
                : c.category();
        LongAdder[] counts = byCategory.computeIfAbsent(category, ignored -> new LongAdder[] {
                new LongAdder(), new LongAdder()});
        counts[0].increment();
        if (reference) counts[1].increment();
    }

    public Report report() {
        Map<String, long[]> categories = new TreeMap<>();
        byCategory.forEach((category, counts) -> categories.put(category, new long[] {counts[0].sum(),
                counts[1].sum()}));
        return new Report(cases.sum(), referenceAccepted.sum(), candidateAccepted.sum(), libsodiumMismatches.sum(),
                onlySunEcRejects.sum(), onlyCandidateRejects.sum(), disagreementCount.sum(),
                List.copyOf(disagreements), categories);
    }

    /** The case name of a published vector without its numeric suffix, so the report stays short. */
    private static String group(String category) {
        return category.substring(category.indexOf('/') + 1).replaceAll("-[0-9]+$", "");
    }

    // ------------------------------------------------------------------ the two checks each module runs

    /** Families in the generated corpus; {@code -Ped25519DifferentialFamilies=N} raises it for a long run. */
    private static final int FAMILIES = Integer.getInteger("ed25519.differential.families", 1_000);
    private static final long SEED = Long.getLong("ed25519.differential.seed", 0x59D13L);
    private static final int VARIANTS = 9;
    private static final int CHUNK = 20_000;

    /** The published vectors: no disagreement with the dual profile, and libsodium's verdict on every one. */
    public static Report assertAgreesOnPublishedVectors(Verifier candidate) {
        Ed25519Differential run = new Ed25519Differential(candidate);
        Ed25519Corpus.published().parallelStream().forEach(run::check);
        Report report = run.report();
        System.out.println("Ed25519 differential, published vectors:\n" + report);
        assertThat(report.disagreements()).isEmpty();
        assertThat(report.disagreementCount()).isZero();
        assertThat(report.onlySunEcRejects()).isZero();
        assertThat(report.libsodiumMismatches()).isZero();
        assertThat(report.cases()).isEqualTo(2_368 + 215 + 17);
        assertThat(report.referenceAccepted()).isPositive();
        return report;
    }

    /** The seeded corpus: no disagreement, and not a vacuous one (honest and mixed-order signatures accepted). */
    public static Report assertAgreesOnGeneratedCorpus(Verifier candidate) {
        Ed25519Differential run = new Ed25519Differential(candidate);
        List<Ed25519Corpus.Case> chunk = new ArrayList<>(CHUNK);
        Ed25519Corpus.generate(SEED, FAMILIES, VARIANTS, c -> {
            chunk.add(c);
            if (chunk.size() == CHUNK) {
                chunk.parallelStream().forEach(run::check);
                chunk.clear();
            }
        });
        chunk.parallelStream().forEach(run::check);
        Report report = run.report();
        System.out.println("Ed25519 differential, generated corpus (seed " + SEED + ", " + FAMILIES
                + " families):\n" + report);
        assertThat(report.disagreements()).isEmpty();
        assertThat(report.disagreementCount()).isZero();
        assertThat(report.onlySunEcRejects()).isZero();
        assertThat(report.cases()).isEqualTo((long) FAMILIES * (VARIANTS + 1));
        assertThat(report.byCategory().get("honest")[1]).isEqualTo(report.byCategory().get("honest")[0]);
        assertThat(report.byCategory().get("mixedExact")[1]).isPositive();
        assertThat(report.byCategory().get("smallOrderKey")[1]).isZero();
        return report;
    }
}
