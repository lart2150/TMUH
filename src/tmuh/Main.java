// TMUH - TiVo Mini Upgrade Helper (TE3 -> TE4 and back)
// Copyright (C) 2026 the TMUH contributors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// This program is free software: you can redistribute it and/or modify it under the terms of the GNU General
// Public License as published by the Free Software Foundation, either version 3 of the License, or (at your
// option) any later version. It is distributed WITHOUT ANY WARRANTY; see the LICENSE file for details.
//
// Not affiliated with, endorsed by, or supported by TiVo or Xperi.

package tmuh;

import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.awt.BorderLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** TMUH, the TiVo Mini Upgrade Helper: opens TiVo's own app on a Mini to upgrade it to TE4 or downgrade it to TE3. */
public final class Main {
    static final String VERSION = "2.0rc1";

    private final JFrame frame = new JFrame("TMUH " + VERSION + " – TiVo Mini Upgrade Helper (TE3 ↔ TE4)");
    private final DefaultComboBoxModel<Discovery.Device> devices = new DefaultComboBoxModel<>();
    private final JComboBox<Discovery.Device> deviceBox = new JComboBox<>(devices);
    private final JCheckBox showAll = new JCheckBox("Show non-Mini TiVos");
    private final JTextField makField = new JTextField(12);
    private final JComboBox<String> localIpBox = new JComboBox<>();
    private final JSpinner portSpin = new JSpinner(new SpinnerNumberModel(8099, 1024, 65535, 1));
    private final JCheckBox pressTivo = new JCheckBox("Press TiVo button first (go to home screen)", true);
    private final JCheckBox debugBox = new JCheckBox("Debug log (page console, JS errors, keys, upgrade result; browser debugger on TCP "
            + DEBUG_PORT + ")", true);
    private static final int DEBUG_PORT = 7001;
    private final JTextArea logArea = new JTextArea(16, 90);
    private final JButton checkBtn = new JButton("Check Mini");
    private final JButton launchBtn = new JButton("Open upgrade app on Mini");
    private final JButton downgradeBtn = new JButton("Downgrade to TE3 (experimental)");
    private final JButton stopBtn = new JButton("Stop server");
    private final JButton closeBtn = new JButton("Close app on Mini");

    private final List<Discovery.Device> allDevices = new ArrayList<>();
    private final UpgradeProxy proxy = new UpgradeProxy(this::log);
    private final DragonflyLog dragonfly = new DragonflyLog(this::log);
    private Discovery discovery;

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) { }
        SwingUtilities.invokeLater(() -> new Main().show());
    }

    private void show() {
        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(BorderFactory.createEmptyBorder(10, 10, 6, 10));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;
        c.gridy = row; c.gridx = 0; c.weightx = 0;
        form.add(new JLabel("1. TiVo Mini:"), c);
        c.gridx = 1; c.weightx = 1;
        deviceBox.setPrototypeDisplayValue(prototype());
        form.add(deviceBox, c);
        c.gridx = 2; c.weightx = 0;
        JButton addIp = new JButton("Add by IP…");
        form.add(addIp, c);
        c.gridx = 3;
        JButton refresh = new JButton("Rescan");
        form.add(refresh, c);

        row++;
        c.gridy = row; c.gridx = 1;
        form.add(showAll, c);

        row++;
        c.gridy = row; c.gridx = 0;
        form.add(new JLabel("2. Media Access Key:"), c);
        c.gridx = 1;
        JPanel makRow = new JPanel(new BorderLayout(6, 0));
        makRow.add(makField, BorderLayout.CENTER);
        form.add(makRow, c);
        c.gridx = 2; c.gridwidth = 2;
        form.add(new JLabel("<html><small>Your account's MAK (on a DVR: Settings › Account &amp; System Info)</small></html>"), c);
        c.gridwidth = 1;

        row++;
        c.gridy = row; c.gridx = 0;
        form.add(new JLabel("3. This PC's address:"), c);
        c.gridx = 1;
        JPanel srvRow = new JPanel(new BorderLayout(6, 0));
        localIpBox.setEditable(true);
        for (InetAddress a : Discovery.localIPv4()) localIpBox.addItem(a.getHostAddress());
        srvRow.add(localIpBox, BorderLayout.CENTER);
        JPanel portP = new JPanel(new BorderLayout(4, 0));
        portP.add(new JLabel("port"), BorderLayout.WEST);
        portSpin.setEditor(new JSpinner.NumberEditor(portSpin, "#"));
        portP.add(portSpin, BorderLayout.CENTER);
        srvRow.add(portP, BorderLayout.EAST);
        form.add(srvRow, c);
        c.gridx = 2; c.gridwidth = 2;
        form.add(stopBtn, c);
        c.gridwidth = 1;

        row++;
        c.gridy = row; c.gridx = 1;
        form.add(pressTivo, c);

        row++;
        c.gridy = row; c.gridx = 1;
        form.add(debugBox, c);

        row++;
        c.gridy = row; c.gridx = 1;
        JPanel btns = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
        btns.add(checkBtn);
        btns.add(new JLabel("   "));
        launchBtn.setFont(launchBtn.getFont().deriveFont(Font.BOLD));
        btns.add(launchBtn);
        btns.add(downgradeBtn);
        btns.add(new JLabel("   "));
        closeBtn.setToolTipText("Leaves TiVo's app without changing anything (sends the Mini to its DVR connection screen)");
        btns.add(closeBtn);
        form.add(btns, c);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane sp = new JScrollPane(logArea);
        sp.setBorder(BorderFactory.createTitledBorder("Log"));

        JLabel notice = new JLabel("<html><small>Unofficial tool, not affiliated with or endorsed by TiVo or Xperi. "
                + "Free software under the GNU GPL v3 or later, with NO WARRANTY. Use at your own risk.</small></html>");
        notice.setBorder(BorderFactory.createEmptyBorder(2, 12, 6, 12));

        frame.getContentPane().add(form, BorderLayout.NORTH);
        frame.getContentPane().add(sp, BorderLayout.CENTER);
        frame.getContentPane().add(notice, BorderLayout.SOUTH);
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                proxy.stop();
                dragonfly.stop();
                if (discovery != null) discovery.close();
            }
        });

        deviceBox.addActionListener(e -> {
            if (rebuilding) return;   // list refresh from discovery, not a user choice
            Discovery.Device sel = (Discovery.Device) deviceBox.getSelectedItem();
            if (sel != null && sel != lastPicked) { lastPicked = sel; pickLocalIpFor(sel); }
        });
        showAll.addActionListener(e -> rebuildList());
        refresh.addActionListener(e -> { log("Rescanning…"); discovery.refresh(); });
        addIp.addActionListener(e -> addByIp());
        checkBtn.addActionListener(e -> { Form f = readForm(); runAsync(() -> check(f, false)); });
        launchBtn.addActionListener(e -> { Form f = readForm(); runAsync(() -> check(f, true)); });
        downgradeBtn.addActionListener(e -> { Form f = readForm(); f.downgrade = true; runAsync(() -> check(f, true)); });
        stopBtn.addActionListener(e -> { proxy.stop(); dragonfly.stop(); });
        closeBtn.addActionListener(e -> { Form f = readForm(); runAsync(() -> closeApp(f)); });

        frame.pack();
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);

        log("TMUH " + VERSION + ": upgrades a Mini to TE4, or downgrades it to TE3 (experimental; needs a TE3 host DVR).");
        log("Looking for TiVo Minis (mDNS + TiVo beacons). TE3 Minis can take up to a minute to show up.");
        log("Use \"Add by IP…\" if yours doesn't appear (the Mini's IP is under Settings › Network).");
        discovery = new Discovery(d -> SwingUtilities.invokeLater(() -> deviceSeen(d)), this::log);
        discovery.start();

        // warm the cache in the background so the first launch is instant (and tivo.com problems show early)
        Thread pf = new Thread(() -> {
            String err = proxy.prefetch();
            if (err != null) log("!! Couldn't download the upgrade app yet: " + err + " (will retry on launch)");
        }, "prefetch");
        pf.setDaemon(true);
        pf.start();
    }

    private static Discovery.Device prototype() {
        Discovery.Device d = new Discovery.Device();
        d.name = "Living Room Mini";
        d.ip = "192.168.100.100";
        d.tsn = "A9300019XXXXXXX";
        d.swVersion = "20.7.4d.RC15-A93-6-A93";
        return d;
    }

    // ------------------------------------------------------------------ device list

    private void deviceSeen(Discovery.Device d) {
        synchronized (allDevices) { deviceSeenLocked(d); }
        rebuildList();
    }

    private void deviceSeenLocked(Discovery.Device d) {
        boolean known = false;
        for (Discovery.Device x : allDevices) {
            if (x == d || (!x.tsn.isEmpty() && x.tsn.equals(d.tsn)) || (x.tsn.isEmpty() && x.ip.equals(d.ip))) {
                if (x != d) { x.ip = d.ip; x.tsn = d.tsn; x.name = d.name; x.swVersion = d.swVersion; }
                known = true;
            }
        }
        if (!known) {
            allDevices.add(d);
            log("Found " + (d.isMini() ? "Mini" : "TiVo") + ": " + d + "  via " + d.source);
        }
    }

    private boolean rebuilding;            // EDT only
    private Discovery.Device lastPicked;   // EDT only

    private void rebuildList() {
        rebuilding = true;
        try {
            rebuildListNow();
        } finally {
            rebuilding = false;
        }
        // first device to appear: pick the PC address for it once
        Discovery.Device sel = (Discovery.Device) deviceBox.getSelectedItem();
        if (sel != null && lastPicked == null) { lastPicked = sel; pickLocalIpFor(sel); }
    }

    private void rebuildListNow() {
        Object sel = deviceBox.getSelectedItem();
        devices.removeAllElements();
        synchronized (allDevices) {
            for (Discovery.Device d : allDevices) {
                if (showAll.isSelected() || d.isMini() || d.tsn.isEmpty()) devices.addElement(d);
            }
        }
        if (sel != null && devices.getIndexOf(sel) >= 0) deviceBox.setSelectedItem(sel);
        else if (devices.getSize() > 0) deviceBox.setSelectedIndex(0);
        deviceBox.repaint();
    }

    private void addByIp() {
        String ip = JOptionPane.showInputDialog(frame, "Mini IP address:", "Add TiVo Mini", JOptionPane.QUESTION_MESSAGE);
        if (ip == null || ip.trim().isEmpty()) return;
        Discovery.Device d = new Discovery.Device();
        d.ip = ip.trim();
        d.name = "Manual";
        d.source = "manual";
        synchronized (allDevices) { allDevices.add(d); }
        log("Added " + d.ip + " (version will be read after MAK login: press Check Mini).");
        rebuildList();
        deviceBox.setSelectedItem(d);   // user action: the listener picks the PC address for it
    }

    private void pickLocalIpFor(Discovery.Device d) {
        if (d == null) return;
        String local = Discovery.localAddressFor(d.ip);
        localIpBox.setSelectedItem(local);
    }

    // ------------------------------------------------------------------ actions

    private void runAsync(Runnable r) {
        checkBtn.setEnabled(false);
        launchBtn.setEnabled(false);
        downgradeBtn.setEnabled(false);
        closeBtn.setEnabled(false);
        Thread t = new Thread(() -> {
            try {
                r.run();
            } finally {
                SwingUtilities.invokeLater(() -> { checkBtn.setEnabled(true); launchBtn.setEnabled(true); downgradeBtn.setEnabled(true); closeBtn.setEnabled(true); });
            }
        }, "action");
        t.setDaemon(true);
        t.start();
    }

    /** Snapshot of the form, taken on the EDT so background work never touches Swing components. */
    private static final class Form {
        Discovery.Device device;
        String ip, tsn, name, mak, localIp, hostName;
        int port;
        boolean pressTivo, debug, downgrade;
    }

    private Form readForm() {
        Form f = new Form();
        f.device = (Discovery.Device) deviceBox.getSelectedItem();
        if (f.device != null) { f.ip = f.device.ip; f.tsn = f.device.tsn; f.name = f.device.name; }
        f.mak = makField.getText().replaceAll("\\s", "");   // tolerate pasted spaces
        f.localIp = String.valueOf(localIpBox.getSelectedItem()).trim();
        f.port = (Integer) portSpin.getValue();
        f.pressTivo = pressTivo.isSelected();
        f.debug = debugBox.isSelected();
        f.hostName = hostDvrName();
        return f;
    }

    /** Logs in with the MAK, reads the Mini's software version, and (if launch) opens the upgrade app. */
    @SuppressWarnings("unchecked")
    private void check(Form f, boolean launch) {
        if (f.device == null) { warn("Pick a Mini first (or use Add by IP…)."); return; }
        if (!f.mak.matches("\\d{10}")) { warn("The Media Access Key is 10 digits."); return; }
        String mak = f.mak, localIp = f.localIp;
        int port = f.port;

        if (launch) {
            log("Getting TiVo's upgrade app from https://" + UpgradeProxy.ORIGIN_HOST + " …");
            String err = proxy.prefetch();
            if (err != null) { warn("Can't fetch TiVo's upgrade app: " + err); return; }
            boolean debug = f.debug;
            proxy.setDebug(debug);
            try {
                if (debug) dragonfly.start(DEBUG_PORT);
                else dragonfly.stop();
            } catch (Exception e) {
                log("Debug: can't listen on TCP " + DEBUG_PORT + " (" + e.getMessage() + "); continuing with the page log only.");
            }
            try {
                proxy.start(port);
            } catch (Exception e) {
                warn("Can't start the local web server on port " + port + ": " + e.getMessage()
                        + "\nPick another port.");
                return;
            }
        }

        log("Connecting to " + f.ip + ":" + MindClient.PORT + " …");
        try (MindClient m = new MindClient(f.ip)) {
            if (!m.authenticate(mak)) {
                warn("The Mini refused the MAK.\n\n"
                        + "• Use the MAK of the TiVo account the Mini is on (any DVR on that account shows it).\n"
                        + "• A Mini that sat unplugged for a long time has expired keys: let it connect to the\n"
                        + "  TiVo service once (it reboots afterwards), then try again.");
                return;
            }
            log("MAK accepted.");
            Map<String, Object> r = m.request("bodyConfigSearch", Json.obj("bodyId", "-"));
            Map<String, Object> cfg = firstOf(r.get("bodyConfig"));
            if (cfg == null) { warn("Unexpected bodyConfigSearch reply: " + Json.write(r)); return; }
            String bodyId = str(cfg.get("bodyId"));
            String sw = str(cfg.get("softwareVersion"));
            String name = str(cfg.get("userDefinedName"));
            if (bodyId.isEmpty()) bodyId = "tsn:" + f.tsn;
            Discovery.Device d = f.device;
            String tsn = bodyId.replace("tsn:", "");
            SwingUtilities.invokeLater(() -> {   // the combo box renders these fields: update them on the EDT
                d.tsn = tsn;
                if (!sw.isEmpty()) d.swVersion = sw;
                if (!name.isEmpty()) d.name = name;
                deviceBox.repaint();
            });
            String clientName = !name.isEmpty() ? name : (f.name == null || f.name.equals("Manual") ? "" : f.name);
            log("Mini: " + (name.isEmpty() ? "?" : name) + "  " + bodyId + "  software " + sw
                    + "  → " + Discovery.generation(sw));
            if (!Discovery.isMiniTsn(bodyId)) log("Note: " + bodyId + " doesn't look like a Mini TSN (A90/A92/A93).");

            if (!launch) {
                log("TE4".equals(Discovery.generation(sw))
                        ? "This Mini is already on TE4 (21.x); it doesn't need the upgrade."
                        : "Ready: press \"Open upgrade app on Mini\".");
                return;
            }
            if (f.downgrade) {
                if (!Discovery.isMiniTsn(bodyId)) {   // on a DVR a downgrade deletes all recordings
                    warn(bodyId + " isn't a Mini (A90/A92/A93). Downgrade is only offered for Minis.");
                    return;
                }
                if (!"TE4".equals(Discovery.generation(sw))) {
                    warn("This Mini runs \"" + sw + "\", not TE4 (21.x). There is nothing to downgrade.");
                    return;
                }
                int[] ok = {JOptionPane.NO_OPTION};
                SwingUtilities.invokeAndWait(() -> ok[0] = JOptionPane.showConfirmDialog(frame,
                        "Open TiVo's downgrade app on this Mini (" + sw + ")?\n\n"
                        + "Only works if the Mini's host DVR runs TE3. With a TE4 host the Mini ignores the\n"
                        + "request: it just connects to the TiVo service and stays on TE4.\n"
                        + "With a TE3 host, expect to confirm twice: the Mini then opens TiVo's own downgrade page.\n"
                        + "If that shows the blue dog, press \"Close app on Mini\" and then this button again.\n\n"
                        + "Experimental: not yet tested with a TE3 host.\n"
                        + "• All settings on the Mini are cleared and Guided Setup must be repeated.\n"
                        + "• TiVo says it takes about an hour. Don't unplug the Mini meanwhile.\n"
                        + "• Afterwards the Mini can't be used with a TE4 DVR.\n\n"
                        + "Nothing changes until you confirm on the TV (thumbs-down ×3 + Select).",
                        "Downgrade to TE3", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE));
                if (ok[0] != JOptionPane.YES_OPTION) return;
            } else if ("TE4".equals(Discovery.generation(sw))) {
                int[] ok = {JOptionPane.NO_OPTION};
                SwingUtilities.invokeAndWait(() -> ok[0] = JOptionPane.showConfirmDialog(frame,
                        "This Mini already runs " + sw + " (TE4).\nOpen the upgrade app anyway?",
                        "Already TE4", JOptionPane.YES_NO_OPTION));
                if (ok[0] != JOptionPane.YES_OPTION) return;
            }

            if (f.pressTivo) {
                log("Sending TiVo button …");
                Map<String, Object> k = m.request("keyEventSend", Json.obj("bodyId", bodyId, "event", "tivo"));
                if (!"success".equals(k.get("type")) && !"success".equals(k.get("status")))
                    log("  (keyEventSend reply: " + Json.write(k) + ")");
                Thread.sleep(3000);
            }

            // Only cosmetic: fills "Your host DVR (…)" on the app's first screen.
            String host = f.hostName;
            String url = "http://" + localIp + ":" + port + UpgradeProxy.APP_PATH
                    // the app picks the operation from this pair: encore on hydra = Mini upgrade, the reverse = Mini downgrade
                    + (f.downgrade ? "?reason=auto&clientUiType=hydra&hostUiType=encore"
                                   : "?reason=auto&clientUiType=encore&hostUiType=hydra")
                    + (host.isEmpty() ? "" : "&hostName=" + enc(host))
                    + (clientName.isEmpty() ? "" : "&clientName=" + enc(clientName))
                    + "&tivo_browser_args=" + enc("--allow-softwaremap-request"
                        + (f.debug ? " --dragonfly=" + localIp + ":" + DEBUG_PORT : ""));
            String uri = "x-tivo:web:" + url;
            log("uiNavigate " + uri);
            Map<String, Object> nav = m.request("uiNavigate", Json.obj("bodyId", bodyId, "uri", uri));
            log("  reply: " + Json.write(nav));
            if ("error".equals(nav.get("type"))) {
                warn("The Mini rejected the navigate: " + str(nav.get("text")) + " " + str(nav.get("code")));
                return;
            }
            log("Sent. Within ~10 s the Mini should fetch the page (watch for its requests below) and show");
            log(f.downgrade
                    ? "the downgrade screen. On the TV: Downgrade → thumbs-down exactly ×3 (a 4th starts over) + Select."
                    : "\"Upgrade Your Mini\". On the TV: Upgrade → confirm the remote → thumbs-up ×3 + Select.");
            if (f.downgrade) {
                log("With a TE3 host the Mini should then open TiVo's own downgrade page: confirm again there. If it shows the");
                log("blue dog instead, press \"Close app on Mini\", then \"Downgrade to TE3\" again, and confirm on that page.");
                log("The second confirmation is the one that should start the downgrade.");
            }
            log("If the TV still shows the app from an earlier launch (upgrade instead of downgrade, or the reverse), the");
            log("Mini ignored this one: press \"Close app on Mini\", then try again.");
            log("Keep this window open until the Mini leaves TiVo's app. If nothing shows up here from the");
            log("Mini's IP, check that the PC firewall allows inbound TCP " + port + " for Java.");
            log("To leave without changing anything: press \"Close app on Mini\" (the remote's TiVo / My Shows keys don't close it).");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            warn("Talking to the Mini failed: " + e.getMessage()
                    + "\n\nIs the Mini on and on the same network? (It must answer on TCP " + MindClient.PORT + ".)");
        }
    }

    /**
     * The Mini's browser ignores the remote's TiVo / My Shows keys and new web launches, but a navigate to a
     * native screen closes it. connecteddvr is the screen the upgrade app itself uses for "change host".
     */
    private void closeApp(Form f) {
        if (f.device == null || f.mak.isEmpty()) { warn("Pick the Mini and enter the MAK first."); return; }
        try (MindClient m = new MindClient(f.ip)) {
            if (!m.authenticate(f.mak)) { warn("The Mini refused the MAK."); return; }
            String bodyId = f.tsn.isEmpty() ? "-" : "tsn:" + f.tsn;
            Map<String, Object> r = m.request("uiNavigate",
                    Json.obj("bodyId", bodyId, "uri", "x-tivo:flash:tivo_hdui?screenName=connecteddvr"));
            log("Close app: " + Json.write(r));
        } catch (Exception e) {
            warn("Talking to the Mini failed: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstOf(Object o) {
        if (o instanceof List && !((List<Object>) o).isEmpty() && ((List<Object>) o).get(0) instanceof Map)
            return (Map<String, Object>) ((List<Object>) o).get(0);
        return null;
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }

    /** Name of the host DVR if exactly one non-Mini TiVo was discovered, else "". */
    private String hostDvrName() {
        String found = "";
        int n = 0;
        synchronized (allDevices) {
            for (Discovery.Device x : allDevices) {
                if (!x.tsn.isEmpty() && !x.isMini()) { found = x.name; n++; }
            }
        }
        return n == 1 ? found : "";
    }

    // ------------------------------------------------------------------ log

    private void warn(String msg) {
        log("!! " + msg.replace("\n", " "));
        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(frame, msg, "TMUH", JOptionPane.WARNING_MESSAGE));
    }

    private void log(String s) {
        String line = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  " + s + "\n";
        SwingUtilities.invokeLater(() -> {
            logArea.append(line);
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }
}
