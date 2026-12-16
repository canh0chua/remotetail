package com.remotetail.remoteserver;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Decides which local address the control socket binds and which client
 * addresses it accepts.
 *
 * The default is Tailscale-only. Binding 0.0.0.0 on a phone exposes a
 * privileged shell (uid 2000, the same identity adb has) to every device on the
 * Wi-Fi network, which is exactly the exposure RemoteTail exists to avoid. Users
 * who need wider reach opt in deliberately; everyone else gets the narrow
 * default without having to think about it.
 *
 * Everything here is pure address classification with no side effects, so the
 * bind decision is testable offline and can be logged for the user without
 * touching the network.
 */
public final class NetworkInterceptor {

    /** Accept only tailnet addresses (100.64.0.0/10). The default. */
    public static final int SCOPE_TAILSCALE = 0;
    /** Accept any reachable client address. */
    public static final int SCOPE_ALL = 1;
    /** Accept the tailnet and the Wi-Fi LAN. */
    public static final int SCOPE_LAN = 2;

    private NetworkInterceptor() {
    }

    static final class BindAddress {
        final InetAddress address;
        final String label;

        BindAddress(InetAddress address, String label) {
            this.address = address;
            this.label = label;
        }

        @Override
        public String toString() {
            return address.getHostAddress() + " (" + label + ")";
        }
    }

    /**
     * The single address the server binds.
     *
     * Tailscale is site-local (100.64.0.0/10) and lives on a tunnel interface,
     * so the filter is interface-scoped to keep it from ever drifting onto the
     * Wi-Fi address. Returns null when nothing matches, e.g. Tailscale is down,
     * which the caller reports as "not started" rather than quietly binding a
     * weaker address.
     */
    static BindAddress bindAddress(int scope, Context context) {
        BindAddress tailscale = tailscaleAddress();
        if (scope == SCOPE_TAILSCALE) {
            return tailscale;
        }
        if (scope == SCOPE_LAN) {
            // One socket cannot bind two addresses; bind the wildcard and let
            // acceptPeer() filter to tailnet + LAN sources. Binding only the
            // tailscale address (the old behaviour) made LAN unreachable.
            return new BindAddress(wildcard(), "all interfaces (tailscale + LAN)");
        }
        return new BindAddress(wildcard(), "all interfaces");
    }

    /**
     * Is a client's source address acceptable under this scope?
     *
     * Checked on every new connection. The bind address already limits who can
     * reach the socket, but re-checking the peer means a future scope change or
     * a multi-homed device cannot widen access silently.
     */
    static boolean acceptPeer(InetAddress peer, int scope) {
        if (peer == null) {
            return false;
        }
        switch (scope) {
            case SCOPE_TAILSCALE:
                return isTailscale(peer);
            case SCOPE_LAN:
                return isTailscale(peer) || isPrivateLan(peer);
            case SCOPE_ALL:
            default:
                return true;
        }
    }

    static boolean isTailscale(InetAddress address) {
        if (!(address instanceof Inet4Address)) {
            return false;
        }
        byte[] b = address.getAddress();
        if (b.length != 4) {
            return false;
        }
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        return first == 100 && second >= 64 && second <= 127;
    }

    static boolean isPrivateLan(InetAddress address) {
        return address instanceof Inet4Address
                && (address.isSiteLocalAddress() || address.isLoopbackAddress())
                && !isTailscale(address);
    }

    private static BindAddress tailscaleAddress() {
        for (NetworkInterface nif : interfaces()) {
            String name = nif.getName();
            if (name == null) {
                continue;
            }
            boolean tunnel = name.startsWith("tun") || name.startsWith("tailscale")
                    || name.startsWith("utun") || name.startsWith("tap");
            if (!tunnel) {
                continue;
            }
            for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                if (isTailscale(addr)) {
                    return new BindAddress(addr, name);
                }
            }
        }
        for (Network network : candidateNetworks()) {
            LinkProperties lp = lpOf(network);
            if (lp == null) {
                continue;
            }
            int transport = transportOf(network);
            if (transport == NetworkCapabilities.TRANSPORT_VPN) {
                for (InetAddress dns : lp.getDnsServers()) {
                    if (isTailscale(dns)) {
                        return new BindAddress(dns, "vpn transport");
                    }
                }
            }
        }
        return null;
    }

    static List<BindAddress> lanAddresses() {
        List<BindAddress> out = new ArrayList<>();
        for (NetworkInterface nif : interfaces()) {
            String name = nif.getName();
            if (name == null) {
                continue;
            }
            for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                if (addr instanceof Inet4Address && addr.isSiteLocalAddress()
                        && !addr.isLoopbackAddress() && !isTailscale(addr)) {
                    out.add(new BindAddress(addr, name));
                }
            }
        }
        boolean found = !out.isEmpty();
        if (!found) {
            for (Network network : candidateNetworks()) {
                LinkProperties lp = lpOf(network);
                if (lp == null) {
                    continue;
                }
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address
                            && la.getAddress().isSiteLocalAddress()
                            && !la.getAddress().isLoopbackAddress()
                            && !isTailscale(la.getAddress())) {
                        out.add(new BindAddress(la.getAddress(), "active transport"));
                    }
                }
            }
        }
        return out;
    }

    private static BindAddress lanAddress() {
        List<BindAddress> all = lanAddresses();
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * Snapshot of the phone's current addresses for the `hello` reply:
     * the Tailscale address (if any, null if down) plus all LAN IPv4s.
     * Side-effect free; no binding, no sockets.
     */
    public static List<BindAddress> snapshotAddresses() {
        List<BindAddress> out = new ArrayList<>();
        BindAddress tailscale = tailscaleAddress();
        if (tailscale != null) {
            out.add(tailscale);
        }
        out.addAll(lanAddresses());
        return out;
    }

    private static InetAddress wildcard() {
        try {
            return InetAddress.getByName("0.0.0.0");
        } catch (Exception e) {
            // Unreachable: 0.0.0.0 always parses.
            throw new IllegalStateException(e);
        }
    }

    private static List<Network> candidateNetworks() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return Collections.emptyList();
        }
        Context context = AppContextHolder.get();
        if (context == null) {
            return Collections.emptyList();
        }
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return Collections.emptyList();
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Network active = cm.getActiveNetwork();
            return active == null ? Collections.<Network>emptyList()
                    : Collections.singletonList(active);
        }
        List<Network> networks = new ArrayList<>();
        Network vpn = null;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpn = n;
                    break;
                }
            }
        } catch (RuntimeException ignored) {
            // Some OEM builds throw rather than returning null here.
        }
        if (vpn != null) {
            networks.add(vpn);
        }
        for (Network n : cm.getAllNetworks()) {
            if (!networks.contains(n)) {
                networks.add(n);
            }
        }
        return networks;
    }

    private static LinkProperties lpOf(Network network) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }
        Context context = AppContextHolder.get();
        if (context == null) {
            return null;
        }
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm == null ? null : cm.getLinkProperties(network);
    }

    private static int transportOf(Network network) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return -1;
        }
        Context context = AppContextHolder.get();
        if (context == null) {
            return -1;
        }
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return -1;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) {
            return -1;
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return NetworkCapabilities.TRANSPORT_VPN;
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return NetworkCapabilities.TRANSPORT_WIFI;
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return NetworkCapabilities.TRANSPORT_CELLULAR;
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return NetworkCapabilities.TRANSPORT_ETHERNET;
        }
        return -1;
    }

    private static List<NetworkInterface> interfaces() {
        List<NetworkInterface> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
            while (e != null && e.hasMoreElements()) {
                NetworkInterface nif = e.nextElement();
                try {
                    if (!nif.isLoopback() && nif.isUp()) {
                        result.add(nif);
                    }
                } catch (SocketException ignored) {
                    // One flaky interface must not abort the whole scan.
                }
            }
        } catch (SocketException ignored) {
        }
        return result;
    }

    /**
     * Human-readable summary for the UI, so a failed start explains itself,
     * e.g. "tailscale 100.x.y.z unavailable, Wi-Fi is 192.0.2.10".
     */
    public static String describe(int scope) {
        if (scope == SCOPE_TAILSCALE) {
            BindAddress tailscale = tailscaleAddress();
            return tailscale == null
                    ? "tailscale: no address (tunnel down)"
                    : tailscale.address.getHostAddress() + " [" + tailscale.label + "]";
        }
        if (scope == SCOPE_LAN) {
            List<String> parts = new ArrayList<>();
            BindAddress tailscale = tailscaleAddress();
            if (tailscale != null) {
                parts.add(tailscale.address.getHostAddress() + " [" + tailscale.label + "]");
            }
            for (BindAddress lan : lanAddresses()) {
                parts.add(lan.address.getHostAddress() + " [" + lan.label + "]");
            }
            return parts.isEmpty() ? "no addresses available" : join(parts, ", ");
        }
        // all interfaces: list everything routable so the user sees the full bind surface
        List<String> addrs = new ArrayList<>();
        for (NetworkInterface nif : interfaces()) {
            for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    addrs.add(addr.getHostAddress() + " [" + nif.getName() + "]");
                }
            }
        }
        addrs.add("0.0.0.0 (all)");
        return join(addrs, ", ");
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}