package chatapp.client;

import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Base64;
import java.util.stream.Collectors;

/**
 * GUI client that writes downloads/autosave paths based on project working directory.
 * Uses System.getProperty("user.dir") to build absolute paths such as:
 *   /home/shruvoru/java/proj4/src/chatapp/logs/downloads/<username>/
 *
 * This updated file ensures:
 * - every received file is copied into the downloads folder (so the menu always shows files),
 * - when user uses Save-As the app also keeps a copy in downloads,
 * - 'Open' uses Desktop API and platform fallbacks (xdg-open / open / explorer),
 * - Received Files dialog enables Open/Save only when selection exists and supports double-click.
 * - increased font size (20pt)
 */
public class ClientGUI extends JFrame {
    private JTextArea chatArea;
    private JTextField messageField;
    private JButton sendBtn;
    private JButton fileBtn;
    private JCheckBox dontSaveCheckbox;
    private volatile PrintWriter out;
    private volatile BufferedReader in;
    private volatile Socket socket;
    private String username;
    private File autoSaveFile;
    private volatile boolean doSave = true;
    private volatile boolean running = false;
    private static final int CHUNK_SIZE = 8 * 1024;
    private final Map<String, TransferInfo> incomingTransfers = new ConcurrentHashMap<>();
    private final Map<String, TransferInfo> outgoingTransfers = new ConcurrentHashMap<>();
    private final List<File> receivedFiles = Collections.synchronizedList(new ArrayList<>());
    private Thread readerThread;
    private final Set<String> pendingEchoes = Collections.synchronizedSet(new HashSet<>());

    private static class TransferInfo {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        String filename;
        long expectedSize = -1;
        long transferred = 0;
        JDialog dlg;
        JProgressBar pb;
    }

    public ClientGUI() {
        super("Chat App - Client");
        initGUI();
    }

    private void initGUI() {
        setSize(1200, 860);
        setLocationRelativeTo(null);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        createMenuBar();

        chatArea = new JTextArea();
        chatArea.setEditable(false);
        chatArea.setLineWrap(true);
        chatArea.setWrapStyleWord(true);
        // font size increased (20pt)
        chatArea.setFont(new Font("SansSerif", Font.PLAIN, 20));

        JScrollPane scroll = new JScrollPane(chatArea);

        JPanel bottom = new JPanel(new BorderLayout(8, 8));
        messageField = new JTextField();
        messageField.setFont(new Font("SansSerif", Font.PLAIN, 18));
        sendBtn = new JButton("Send");
        sendBtn.setFont(new Font("SansSerif", Font.PLAIN, 16));
        fileBtn = new JButton("Send File");
        fileBtn.setFont(new Font("SansSerif", Font.PLAIN, 16));
        dontSaveCheckbox = new JCheckBox("Don't Save (local & server)");
        dontSaveCheckbox.setFont(new Font("SansSerif", Font.PLAIN, 14));

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 8));
        right.add(fileBtn);
        right.add(sendBtn);

        bottom.add(messageField, BorderLayout.CENTER);
        bottom.add(right, BorderLayout.EAST);
        bottom.add(dontSaveCheckbox, BorderLayout.NORTH);

        add(scroll, BorderLayout.CENTER);
        add(bottom, BorderLayout.SOUTH);

        sendBtn.addActionListener(e -> sendMessage());
        messageField.addActionListener(e -> sendMessage());
        fileBtn.addActionListener(e -> chooseAndSendFile());
        dontSaveCheckbox.addItemListener(e -> {
            doSave = !dontSaveCheckbox.isSelected();
            if (out != null) out.println("/don'tsave");
            if (!doSave) clearChat();
        });

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) { shutdown(); }
        });

        setVisible(true);
        SwingUtilities.invokeLater(() -> messageField.requestFocusInWindow());
    }

    private void createMenuBar() {
        JMenuBar mb = new JMenuBar();
        JMenu view = new JMenu("View");
        JMenuItem openFolder = new JMenuItem("Open Downloads Folder");
        openFolder.addActionListener(e -> openDownloadsFolder());
        JMenuItem showFiles = new JMenuItem("Show Received Files");
        showFiles.addActionListener(e -> showReceivedFilesDialog());
        view.add(openFolder);
        view.add(showFiles);
        mb.add(view);
        setJMenuBar(mb);
    }

    /**
     * Attempt to open the downloads folder using Desktop API first,
     * then platform fallbacks (xdg-open / open / explorer).
     */
    private void openDownloadsFolder() {
        if (username == null || username.isEmpty()) { JOptionPane.showMessageDialog(this, "No username set."); return; }
        File folder = getDownloadsFolder();
        if (!folder.exists() || !folder.isDirectory()) {
            folder.mkdirs();
            JOptionPane.showMessageDialog(this, "No downloaded files. Folder created:\n" + folder.getAbsolutePath());
            return;
        }

        // Try Desktop.open
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(folder);
                return;
            }
        } catch (Throwable ignored) {}

        // Fallbacks by OS
        try {
            String os = System.getProperty("os.name").toLowerCase();
            Process p;
            if (os.contains("linux")) {
                p = new ProcessBuilder("xdg-open", folder.getAbsolutePath()).start();
                if (p.waitFor() == 0) return;
            } else if (os.contains("mac")) {
                p = new ProcessBuilder("open", folder.getAbsolutePath()).start();
                if (p.waitFor() == 0) return;
            } else if (os.contains("win")) {
                p = new ProcessBuilder("explorer", folder.getAbsolutePath()).start();
                if (p.waitFor() == 0) return;
            }
        } catch (Throwable ignored) {}

        JOptionPane.showMessageDialog(this, "Unable to open folder: " + folder.getAbsolutePath());
    }

    /**
     * Show a dialog listing received files (reads downloads folder).
     * List items show filename, tooltip shows full path. Open/Save enabled when item selected.
     */
    private void showReceivedFilesDialog() {
        if (username == null || username.isEmpty()) { JOptionPane.showMessageDialog(this, "No username set."); return; }
        File folder = getDownloadsFolder();
        if (!folder.exists() || !folder.isDirectory()) { JOptionPane.showMessageDialog(this, "No downloaded files."); return; }

        File[] files = folder.listFiles();
        if (files == null || files.length == 0) { JOptionPane.showMessageDialog(this, "No downloaded files."); return; }

        // Sort by lastModified desc
        List<File> sorted = Arrays.stream(files)
                .filter(File::isFile)
                .sorted((a,b) -> Long.compare(b.lastModified(), a.lastModified()))
                .collect(Collectors.toList());

        JDialog d = new JDialog(this, "Received Files", true);
        d.setSize(700, 450);
        d.setLocationRelativeTo(this);

        DefaultListModel<File> model = new DefaultListModel<>();
        for (File f : sorted) model.addElement(f);

        JList<File> list = new JList<>(model);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFont(new Font("SansSerif", Font.PLAIN, 14));
        list.setCellRenderer((j, value, index, isSelected, cellHasFocus) -> {
            JLabel label = new JLabel(value.getName());
            label.setOpaque(true);
            label.setToolTipText(value.getAbsolutePath());
            if (isSelected) {
                label.setBackground(j.getSelectionBackground());
                label.setForeground(j.getSelectionForeground());
            } else {
                label.setBackground(j.getBackground());
                label.setForeground(j.getForeground());
            }
            return label;
        });

        JScrollPane sp = new JScrollPane(list);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton open = new JButton("Open");
        JButton saveAs = new JButton("Save As...");
        JButton close = new JButton("Close");

        // Initially disabled until user selects
        open.setEnabled(false);
        saveAs.setEnabled(false);

        // enable buttons when selection changes
        list.addListSelectionListener(e -> {
            boolean sel = list.getSelectedIndex() != -1;
            open.setEnabled(sel);
            saveAs.setEnabled(sel);
        });

        // double-click to open
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    File sel = list.getSelectedValue();
                    if (sel != null) openFileWithFallback(sel);
                }
            }
        });

        open.addActionListener(ev -> {
            File sel = list.getSelectedValue();
            if (sel == null) return;
            openFileWithFallback(sel);
        });

        saveAs.addActionListener(ev -> {
            File sel = list.getSelectedValue();
            if (sel == null) return;
            JFileChooser c = new JFileChooser();
            c.setSelectedFile(new File(sel.getName()));
            if (c.showSaveDialog(d) == JFileChooser.APPROVE_OPTION) {
                File dest = c.getSelectedFile();
                try {
                    dest.getParentFile().mkdirs();
                    Files.copy(sel.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    JOptionPane.showMessageDialog(d, "Saved to: " + dest.getAbsolutePath());
                } catch (IOException ex) {
                    JOptionPane.showMessageDialog(d, "Save failed: " + ex.getMessage());
                }
            }
        });

        close.addActionListener(ev -> d.dispose());
        btns.add(open); btns.add(saveAs); btns.add(close);

        d.setLayout(new BorderLayout());
        d.add(sp, BorderLayout.CENTER);
        d.add(btns, BorderLayout.SOUTH);
        d.setVisible(true);
    }

    /**
     * Try Desktop.open(...) first, then fall back to platform commands.
     * Shows an error dialog if all attempts fail.
     */
    private void openFileWithFallback(File f) {
        if (f == null) return;
        String path = f.getAbsolutePath();
        // try Desktop API
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(f);
                return;
            }
        } catch (Throwable t) {
            // continue to fallback
        }

        // platform fallback
        try {
            String os = System.getProperty("os.name").toLowerCase();
            Process p;
            if (os.contains("linux")) {
                p = new ProcessBuilder("xdg-open", path).start();
                if (p.waitFor() == 0) return;
            } else if (os.contains("mac")) {
                p = new ProcessBuilder("open", path).start();
                if (p.waitFor() == 0) return;
            } else if (os.contains("win")) {
                p = new ProcessBuilder("explorer", path).start();
                if (p.waitFor() == 0) return;
            }
        } catch (Throwable t) {
            // ignore and show error below
        }

        // if we reach here nothing succeeded
        JOptionPane.showMessageDialog(this, "Unable to open file: " + path);
    }

    private void openFile(File f) {
        if (f == null) return;
        if (!f.exists()) { JOptionPane.showMessageDialog(this, "File does not exist: " + f.getAbsolutePath()); return; }
        openFileWithFallback(f);
    }

    private void clearChat() { SwingUtilities.invokeLater(() -> chatArea.setText("")); }

    private void appendChat(String s) {
        SwingUtilities.invokeLater(() -> {
            chatArea.append(s + "\n");
            chatArea.setCaretPosition(chatArea.getDocument().getLength());
        });
        if (doSave && autoSaveFile != null) {
            try (BufferedWriter w = new BufferedWriter(new FileWriter(autoSaveFile, true))) { w.write(s + "\n"); } catch (IOException ignored) {}
        }
    }

    private void appendSystem(String s) { SwingUtilities.invokeLater(() -> { chatArea.append(s + "\n"); chatArea.setCaretPosition(chatArea.getDocument().getLength()); }); }

    private void sendMessage() {
        String txt = messageField.getText().trim();
        if (txt.isEmpty()) return;
        String id = UUID.randomUUID().toString();
        String toSend = "MSG::" + id + "::" + txt;
        if (username != null) pendingEchoes.add(username + "::" + id);
        if (out != null) out.println(toSend);
        appendChat("Me: " + txt);
        messageField.setText("");
    }

    private void chooseAndSendFile() {
        if (out == null) { JOptionPane.showMessageDialog(this, "Not connected."); return; }
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File f = chooser.getSelectedFile();
            new UploadWorker(f).execute();
        }
    }

    private class UploadWorker extends SwingWorker<Void, Integer> {
        private final File file;
        private final String id;
        private TransferInfo info;

        UploadWorker(File file) {
            this.file = file;
            this.id = UUID.randomUUID().toString();
        }

        @Override
        protected Void doInBackground() {
            try {
                long total = file.length();
                info = new TransferInfo();
                info.filename = file.getName();
                info.expectedSize = total;
                SwingUtilities.invokeLater(() -> {
                    info.dlg = new JDialog(ClientGUI.this, "Uploading " + file.getName(), false);
                    info.pb = new JProgressBar(0, 100);
                    info.pb.setStringPainted(true);
                    info.dlg.setLayout(new BorderLayout(8, 8));
                    info.dlg.add(new JLabel("Uploading: " + file.getName()), BorderLayout.NORTH);
                    info.dlg.add(info.pb, BorderLayout.CENTER);
                    info.dlg.setSize(400, 100);
                    info.dlg.setLocationRelativeTo(ClientGUI.this);
                    info.dlg.setVisible(true);
                });
                outgoingTransfers.put(id, info);
                out.println("FILE_START::" + id + "::" + encode(file.getName()) + "::" + total);
                appendSystem("📤 Starting upload: " + file.getName());
                try (InputStream fis = Files.newInputStream(file.toPath())) {
                    byte[] buf = new byte[CHUNK_SIZE];
                    int r;
                    long sent = 0;
                    while ((r = fis.read(buf)) != -1) {
                        byte[] actual = (r == buf.length) ? buf : Arrays.copyOf(buf, r);
                        String b64 = Base64.getEncoder().encodeToString(actual);
                        out.println("FILE_CHUNK::" + id + "::" + b64);
                        sent += r;
                        int perc = (int) ((total > 0) ? Math.min(100, (sent * 100) / total) : 0);
                        publish(perc);
                    }
                }
                out.println("FILE_END::" + id);
                appendSystem("📤 Finished upload: " + file.getName());
            } catch (IOException e) {
                appendSystem("⚠ Upload failed: " + e.getMessage());
            }
            return null;
        }

        @Override
        protected void process(List<Integer> chunks) {
            int last = chunks.get(chunks.size() - 1);
            if (info != null && info.pb != null) info.pb.setValue(last);
        }

        @Override
        protected void done() {
            TransferInfo t = outgoingTransfers.remove(id);
            if (t != null && t.dlg != null) SwingUtilities.invokeLater(() -> t.dlg.dispose());
        }
    }

    private String encode(String s) { return s.replace("::", "__COLONCOLON__"); }
    private String decode(String s) { return s.replace("__COLONCOLON__", "::"); }

    /**
     * Build downloads folder path using the JVM working dir so the final path is absolute.
     */
    private File getDownloadsFolder() {
        String projectRoot = System.getProperty("user.dir");
        return new File(projectRoot + File.separator + "src" + File.separator + "chatapp" + File.separator + "logs" + File.separator + "downloads" + File.separator + username + File.separator);
    }

    /**
     * Connect to server and start reader thread.
     */
    public void connectToServer(String host, int port, String username) {
        this.username = username;
        new Thread(() -> {
            try {
                socket = new Socket(host, port);
                in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                out = new PrintWriter(socket.getOutputStream(), true);
                out.println(username);
                if (doSave) out.println("/GET_HISTORY"); else out.println("/NO_HISTORY");

                // build absolute autosave path using project root
                String projectRoot = System.getProperty("user.dir");
                autoSaveFile = new File(projectRoot + File.separator + "src" + File.separator + "chatapp" + File.separator + "logs" + File.separator + username + "_chat_autosave.txt");
                autoSaveFile.getParentFile().mkdirs();

                File down = getDownloadsFolder();
                down.mkdirs();

                if (doSave && autoSaveFile.exists()) {
                    try (BufferedReader r = new BufferedReader(new FileReader(autoSaveFile))) {
                        String l; while ((l = r.readLine()) != null) appendChat(l);
                    } catch (IOException ignored) {}
                }

                running = true;
                readerThread = new Thread(this::readLoop, "reader-" + username);
                readerThread.setDaemon(true);
                readerThread.start();

                SwingUtilities.invokeLater(() -> messageField.requestFocusInWindow());
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "Connect failed: " + e.getMessage()));
                shutdown();
            }
        }, "connector").start();
    }

    private void readLoop() {
        try {
            String line;
            while (running && (line = in.readLine()) != null) {
                if (line.startsWith("FILE_START::")) {
                    String[] p = line.split("::", 4);
                    if (p.length >= 4) {
                        String id = p[1];
                        String fname = decode(p[2]);
                        long size = -1;
                        try { size = Long.parseLong(p[3]); } catch (Exception ignored) {}
                        TransferInfo ti = new TransferInfo();
                        ti.filename = fname;
                        ti.expectedSize = size;
                        ti.transferred = 0;
                        SwingUtilities.invokeLater(() -> {
                            ti.dlg = new JDialog(ClientGUI.this, "Receiving " + fname, false);
                            ti.pb = new JProgressBar(0, 100);
                            ti.pb.setStringPainted(true);
                            ti.dlg.setLayout(new BorderLayout(8, 8));
                            ti.dlg.add(new JLabel("Receiving: " + fname), BorderLayout.NORTH);
                            ti.dlg.add(ti.pb, BorderLayout.CENTER);
                            ti.dlg.setSize(400, 100);
                            ti.dlg.setLocationRelativeTo(ClientGUI.this);
                            ti.dlg.setVisible(true);
                        });
                        incomingTransfers.put(p[1], ti);
                        appendSystem("📥 Incoming file start: " + fname);
                    }
                    continue;
                }

                if (line.startsWith("FILE_CHUNK::")) {
                    String[] p = line.split("::", 3);
                    if (p.length == 3) {
                        String id = p[1];
                        String b64 = p[2];
                        TransferInfo ti = incomingTransfers.get(id);
                        if (ti != null) {
                            byte[] bytes = Base64.getDecoder().decode(b64);
                            ti.transferred += bytes.length;
                            try { ti.baos.write(bytes); } catch (IOException ignored) {}
                            if (ti.pb != null && ti.expectedSize > 0) {
                                int perc = (int) Math.min(100, (ti.transferred * 100) / ti.expectedSize);
                                SwingUtilities.invokeLater(() -> ti.pb.setValue(perc));
                            }
                        }
                    }
                    continue;
                }

                if (line.startsWith("FILE_END::")) {
                    String[] p = line.split("::", 2);
                    if (p.length == 2) {
                        String id = p[1];
                        TransferInfo ti = incomingTransfers.remove(id);
                        if (ti != null) {
                            if (ti.dlg != null) SwingUtilities.invokeLater(() -> ti.dlg.dispose());
                            final byte[] data = ti.baos.toByteArray();
                            final String suggested = (ti.filename != null && !ti.filename.isEmpty()) ? ti.filename : (id + ".bin");
                            SwingUtilities.invokeLater(() -> {
                                JFileChooser chooser = new JFileChooser();
                                chooser.setSelectedFile(new File(suggested));
                                int res = chooser.showSaveDialog(ClientGUI.this);
                                File savedTarget = null;
                                if (res == JFileChooser.APPROVE_OPTION) {
                                    File sel = chooser.getSelectedFile();
                                    try {
                                        sel.getParentFile().mkdirs();
                                        try (FileOutputStream fos = new FileOutputStream(sel)) { fos.write(data); }
                                        appendSystem("📂 File saved: " + sel.getAbsolutePath());
                                        savedTarget = sel;
                                    } catch (IOException ex) {
                                        appendSystem("⚠ Save failed: " + ex.getMessage());
                                    }
                                }
                                // Always ensure a copy into downloads folder
                                File down = getDownloadsFolder();
                                down.mkdirs();
                                try {
                                    String name = (savedTarget != null) ? savedTarget.getName() : suggested;
                                    File target = new File(down, System.currentTimeMillis() + "_" + name);
                                    try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
                                    appendSystem("📂 File copied to downloads: " + target.getAbsolutePath());
                                    receivedFiles.add(target);
                                } catch (IOException ex) {
                                    appendSystem("⚠ Failed to copy into downloads: " + ex.getMessage());
                                }
                            });
                        }
                    }
                    continue;
                }

                if (line.startsWith("MSG::")) {
                    String[] p = line.split("::", 4);
                    if (p.length == 4) {
                        String sender = p[1];
                        String id = p[2];
                        String txt = p[3];
                        if (username != null && username.equals(sender) && pendingEchoes.remove(sender + "::" + id)) continue;
                        appendChat(sender + ": " + txt);
                        continue;
                    }
                }

                appendChat(line);
            }
        } catch (IOException e) {
            if (running) appendSystem("⚠ Disconnected: " + e.getMessage());
        } finally {
            running = false;
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            if (out != null) out.close();
            try { if (socket != null && !socket.isClosed()) socket.close(); } catch (IOException ignored) {}
        }
    }

    private void shutdown() {
        running = false;
        try { if (out != null) out.println("/exit"); } catch (Exception ignored) {}
        try { if (readerThread != null) readerThread.interrupt(); } catch (Exception ignored) {}
        try { if (in != null) in.close(); } catch (IOException ignored) {}
        try { if (socket != null && !socket.isClosed()) socket.close(); } catch (IOException ignored) {}
        if (out != null) out.close();
        appendSystem("⚙ Disconnected.");
        SwingUtilities.invokeLater(this::dispose);
    }

    // ---- main: validate host and port (regex)
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            ClientGUI gui = new ClientGUI();

            String host;
            do {
                host = JOptionPane.showInputDialog(gui, "Enter server host (must be 'localhost'):", "localhost");
                if (host == null) { gui.shutdown(); return; }
                host = host.trim();
            } while (!host.equals("localhost"));

            String username = JOptionPane.showInputDialog(gui, "Enter your username:");
            if (username == null || username.trim().isEmpty()) { gui.shutdown(); return; }

            String portInput;
            java.util.regex.Pattern p = java.util.regex.Pattern.compile("^(1234|2345)$");
            do {
                portInput = JOptionPane.showInputDialog(gui, "Enter server port (only 1234 or 2345):", "1234");
                if (portInput == null) { gui.shutdown(); return; }
                portInput = portInput.trim();
                if (!p.matcher(portInput).matches()) {
                    JOptionPane.showMessageDialog(gui, "Invalid port! Please enter 1234 or 2345.");
                } else break;
            } while (true);

            int port = Integer.parseInt(portInput);
            gui.connectToServer(host, port, username.trim());
        });
    }
}

