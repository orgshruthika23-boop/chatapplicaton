package chatapp.server;

import chatapp.util.Logger;
import chatapp.util.Logger.ChatMessage;

import java.io.*;
import java.net.Socket;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Handles one client connection. Supports:
 *  - text messages (MSG::id::text)
 *  - private messages starting with @username
 *  - file transfer protocol using FILE_START::id::filename::size, FILE_CHUNK::id::b64, FILE_END::id
 *  - offline message delivery (private & group) stored in text files
 *  - optional per-client "don't save" toggle via /don'tsave
 */
public class ClientHandler implements Runnable {
    private Socket socket;
    private BufferedReader in;
    PrintWriter out;
    private CopyOnWriteArrayList<ClientHandler> clients;
    String username;
    private String serverName;
    private volatile boolean doSave = true;
    private static final Map<String, FileOutputStream> serverFileOutputs = new ConcurrentHashMap<>();

    public ClientHandler(Socket socket, CopyOnWriteArrayList<ClientHandler> clients, String serverName) {
        this.socket = socket;
        this.clients = clients;
        this.serverName = serverName;
    }

    public void run() {
        try {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            out = new PrintWriter(socket.getOutputStream(), true);

            out.println("Enter your username:");
            username = in.readLine();
            if (username == null || username.trim().isEmpty()) { closeConnection(); return; }
            username = username.trim();

            // client may request history, server will send if asked
            String historyCmd = in.readLine();
            if (historyCmd != null && historyCmd.equals("/GET_HISTORY")) sendUserHistory();

            // deliver any offline messages saved as files
            sendOfflineMessages();
            sendOfflineGroupMessages();

            broadcast("🔔 " + username + " joined the chat");
            Logger.logServerIfAllowed(serverName, username + " joined", doSave);

            String message;
            while ((message = in.readLine()) != null) {
                if (message.equalsIgnoreCase("/exit")) break;
                if (message.equalsIgnoreCase("/don'tsave") || message.equalsIgnoreCase("/dontsave")) {
                    doSave = !doSave;
                    continue;
                }

                // structured messages: MSG::id::text
                if (message.startsWith("MSG::")) {
                    String[] p = message.split("::", 3);
                    if (p.length == 3) {
                        String id = p[1];
                        String text = p[2];
                        String outMsg = "MSG::" + username + "::" + id + "::" + text;
                        for (ClientHandler ch : clients) if (ch != null && ch.out != null) ch.out.println(outMsg);
                        if (doSave) Logger.saveChatMessage(serverName, username, new ChatMessage(System.currentTimeMillis(), username, text, false, null, "MSG"));
                        continue;
                    }
                }

                // private message: @username message
                if (message.startsWith("@")) {
                    int spaceIndex = message.indexOf(" ");
                    if (spaceIndex != -1) {
                        String targetUser = message.substring(1, spaceIndex);
                        String privateMsg = message.substring(spaceIndex + 1);
                        sendPrivateMessage(targetUser, privateMsg);
                    } else {
                        out.println("⚠ Invalid private message format. Use: @username message");
                    }
                    continue;
                }

                // file protocol
                if (message.startsWith("FILE_START::")) { forwardToAll(message); handleServerFileStart(message); continue; }
                if (message.startsWith("FILE_CHUNK::")) { forwardToAll(message); handleServerFileChunk(message); continue; }
                if (message.startsWith("FILE_END::")) { forwardToAll(message); handleServerFileEnd(message); continue; }

                // plain broadcast
                broadcast(username + ": " + message);
                if (doSave) Logger.saveChatMessage(serverName, username, new ChatMessage(System.currentTimeMillis(), username, message, false, null, "MSG"));
                Logger.logServerIfAllowed(serverName, username + ": " + message, doSave);
            }
        } catch (IOException e) {
            System.err.println("Connection error for " + username + " on " + serverName + ": " + e.getMessage());
        } finally {
            closeConnection();
        }
    }

    // server-side saving while receiving file chunks (keeps server copy)
    private void handleServerFileStart(String message) {
        String[] p = message.split("::", 4);
        if (p.length < 4) return;
        String id = p[1];
        String filename = decode(p[2]);
        if (!doSave) return;
        try {
            File folder = new File("src/chatapp/logs/files/" + serverName + "/");
            if (!folder.exists()) folder.mkdirs();
            File outFile = new File(folder, System.currentTimeMillis() + "_" + filename);
            FileOutputStream fos = new FileOutputStream(outFile);
            serverFileOutputs.put(id, fos);
            Logger.saveChatMessage(serverName, username, new ChatMessage(System.currentTimeMillis(), username, "FILE START " + filename, false, null, "FILE"));
        } catch (IOException e) {
            System.err.println("Error preparing server file output: " + e.getMessage());
        }
    }

    private void handleServerFileChunk(String message) {
        String[] p = message.split("::", 3);
        if (p.length < 3) return;
        String id = p[1];
        String b64 = p[2];
        FileOutputStream fos = serverFileOutputs.get(id);
        if (fos == null) return;
        try { byte[] bytes = Base64.getDecoder().decode(b64); fos.write(bytes); } catch (IOException e) { System.err.println("Error writing server file chunk: " + e.getMessage()); }
    }

    private void handleServerFileEnd(String message) {
        String[] p = message.split("::", 2);
        if (p.length < 2) return;
        String id = p[1];
        FileOutputStream fos = serverFileOutputs.remove(id);
        if (fos != null) {
            try { fos.close(); } catch (IOException ignored) {}
            if (doSave) Logger.saveChatMessage(serverName, username, new ChatMessage(System.currentTimeMillis(), username, "FILE END " + id, false, null, "FILE"));
        }
    }

    private void forwardToAll(String msg) {
        for (ClientHandler ch : clients) if (ch != null && ch.out != null) ch.out.println(msg);
    }

    private void sendPrivateMessage(String targetUser, String msg) {
        boolean found = false;
        for (ClientHandler ch : clients) {
            if (ch != null && ch.username != null && ch.username.equals(targetUser)) {
                ch.out.println("(Private) " + username + ": " + msg);
                out.println("(Private to " + targetUser + ") " + msg);
                if (doSave) Logger.saveChatMessage(serverName, username, new ChatMessage(System.currentTimeMillis(), username, msg, true, targetUser, "MSG"));
                if (ch.doSave) Logger.saveChatMessage(serverName, ch.username, new ChatMessage(System.currentTimeMillis(), username, msg, true, ch.username, "MSG"));
                Logger.logServerIfAllowed(serverName, "(Private) " + username + " -> " + targetUser + ": " + msg, ch.doSave);
                found = true;
                break;
            }
        }
        if (!found) out.println("⚠ User " + targetUser + " is offline or not connected.");
    }

    private void sendUserHistory() {
        List<ChatMessage> list = Logger.loadChatHistory(serverName, username);
        if (list == null || list.isEmpty()) return;
        out.println("📂 Your previous serialized messages:");
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        for (ChatMessage cm : list) out.println(sdf.format(new java.util.Date(cm.timestamp)) + " - " + cm.sender + (cm.isPrivate ? (" -> " + cm.recipient) : "") + " : " + cm.content);
    }

    // reads a simple text file (offline private messages) and sends to client
    private void sendOfflineMessages() {
        File file = new File("src/chatapp/logs/offline_messages/" + username + "_" + serverName + ".txt");
        if (!file.exists()) return;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            out.println("📨 You have offline private messages:");
            String msg;
            while ((msg = reader.readLine()) != null) out.println(msg);
        } catch (IOException e) { System.err.println("Error reading offline messages: " + e.getMessage()); }
        file.delete();
    }

    private void sendOfflineGroupMessages() {
        File file = new File("src/chatapp/logs/offline_group_messages/" + username + "_" + serverName + ".txt");
        if (!file.exists()) return;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            out.println("📨 You have offline group messages:");
            String msg;
            while ((msg = reader.readLine()) != null) out.println(msg);
        } catch (IOException e) { System.err.println("Error reading offline group messages: " + e.getMessage()); }
        file.delete();
    }

    private void broadcast(String msg) {
        for (ClientHandler ch : clients) if (ch != null && ch.out != null) ch.out.println(msg);
        Logger.logServerIfAllowed(serverName, msg, doSave);
    }

    private void closeConnection() {
        String leftMsg = (username != null && !username.trim().isEmpty()) ? ("❌ " + username + " left the chat") : null;
        try {
            clients.remove(this);
            if (leftMsg != null) broadcast(leftMsg);
            Logger.logServerIfAllowed(serverName, (username != null ? username : "Unknown") + " left", doSave);
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            if (out != null) out.close();
            if (socket != null && !socket.isClosed()) socket.close();
        } catch (IOException e) {
            System.err.println("Error closing socket for " + username + ": " + e.getMessage());
        }
    }

    // helper to decode filenames that used encode() before sending
    private String decode(String s) {
        if (s == null) return null;
        return s.replace("__COLONCOLON__", "::");
    }
}

