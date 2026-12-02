package org.medianexus.netguard;

import java.io.FileWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The JVM tests' guard (P41, 2 Dec 2026): no test may reach the network. Every name but
 * localhost is refused here, before any connection, and written down with the app's and the
 * tests' frames that asked; the Gradle test task then fails, naming them (app/build.gradle.kts).
 * Never in the app: it is on the unit tests' classpath alone.
 */
public final class NetGuard extends InetAddressResolverProvider {
    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                String name = host.toLowerCase(Locale.ROOT);
                if (name.equals("localhost") || name.endsWith(".localhost")) return builtin.lookupByName(host, policy);
                // The machine's own name, if it leads only inside the machine or its network.
                if (name.equals(ownName())) {
                    java.util.List<InetAddress> found = builtin.lookupByName(host, policy).collect(Collectors.toList());
                    if (found.stream().allMatch(a -> a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress())) return found.stream();
                }
                record(host);
                throw new UnknownHostException("The JVM tests may not reach the network (app/src/testGuard): " + host);
            }

            @Override
            public String lookupByAddress(byte[] address) throws UnknownHostException {
                return builtin.lookupByAddress(address);
            }
        };
    }

    private static String ownName() {
        try {
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/etc/hostname"))).trim().toLowerCase(Locale.ROOT);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    @Override
    public String name() {
        return "nexus-test-network-guard";
    }

    private static synchronized void record(String host) {
        String log = System.getProperty("nexus.netguard.log");
        String frames = Arrays.stream(Thread.currentThread().getStackTrace())
            .map(StackTraceElement::toString)
            .filter(f -> f.startsWith("org.medianexus."))
            .limit(6)
            .collect(Collectors.joining(" < "));
        String line = host + " <- [" + Thread.currentThread().getName() + "] " + frames + "\n";
        System.err.print("NETWORK REFUSED: " + line);
        if (log == null) return;
        try (FileWriter out = new FileWriter(log, true)) {
            out.write(line);
        } catch (IOException ignored) {
        }
    }
}
