package de.empireblocks.viewDistanceTweaks.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Folding a kernel string down to the part that distinguishes one server from another.
 *
 * bStats' own Operating System chart drills down on os.version, which on Linux is the raw
 * kernel string. 90% of this plugin's servers therefore scatter across ~94 slices with the
 * largest holding under 10%, while Windows sits tidily under "Windows 11". The strings
 * below are the real ones from that chart.
 */
class OsGroupingTest {

    /** Kernel versions taken verbatim from the plugin's own bStats data. */
    private static final List<String> REAL = List.of(
            "6.8.0-137-generic", "7.0.0-29-generic", "6.12.95+deb13-amd64", "6.8.0-124-generic",
            "5.15.204-1.el8.elrepo.x86_64", "6.1.0-50-amd64", "9.27.152-custom",
            "6.1.0-52-cloud-amd64", "5.10.0-20-amd64", "5.10.110-20-rockchip",
            "4.9.118-24343300", "6.19.1-1.el8.elrepo.x86_64", "6.18.34+rpt-rpi-v8",
            "7.1.4-200.nobara.fc44.x86_64", "6.17.0-1017-aws");

    @Test
    @DisplayName("a kernel string collapses to its series")
    void seriesIsExtracted() {
        assertEquals("6.8",  BStatsSetup.kernelSeries("6.8.0-137-generic"));
        assertEquals("6.12", BStatsSetup.kernelSeries("6.12.95+deb13-amd64"));
        assertEquals("5.15", BStatsSetup.kernelSeries("5.15.204-1.el8.elrepo.x86_64"));
        assertEquals("6.18", BStatsSetup.kernelSeries("6.18.34+rpt-rpi-v8"));
        assertEquals("7.1",  BStatsSetup.kernelSeries("7.1.4-200.nobara.fc44.x86_64"));
        assertEquals("4.9",  BStatsSetup.kernelSeries("4.9.118-24343300"));
    }

    @Test
    @DisplayName("the real data collapses from dozens of slices to a readable handful")
    void realWorldDataCollapses() {
        Set<String> grouped = new LinkedHashSet<>();
        for (String v : REAL) grouped.add(BStatsSetup.kernelSeries(v));

        // Three pairs in this sample are the same kernel series wearing different build
        // suffixes, and the default chart draws each as its own slice:
        //   6.8.0-137-generic      / 6.8.0-124-generic
        //   6.1.0-50-amd64         / 6.1.0-52-cloud-amd64
        //   5.10.0-20-amd64        / 5.10.110-20-rockchip
        assertEquals(REAL.size() - 3, grouped.size(),
                "three pairs share a series in this sample: " + grouped);
        for (String series : List.of("6.8", "6.1", "5.10")) {
            assertTrue(grouped.contains(series), "missing " + series + " in " + grouped);
        }
    }

    @Test
    @DisplayName("an unexpected version is passed through rather than dropped")
    void unparseableVersionSurvives() {
        assertEquals("unknown", BStatsSetup.kernelSeries(null));
        assertEquals("unknown", BStatsSetup.kernelSeries("   "));
        assertEquals("something-odd", BStatsSetup.kernelSeries("something-odd"));
    }

    @Test
    @DisplayName("the chart reports exactly one server, under one family")
    void chartShapeIsOneEntry() {
        var os = BStatsSetup.groupedOs();
        assertEquals(1, os.size(), "one family per server");
        var inner = os.values().iterator().next();
        assertEquals(1, inner.size(), "one detail per server");
        assertEquals(1, inner.values().iterator().next(), "counted once");
    }
}
