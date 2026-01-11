package chatapp.util;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Logger utility - creates directories, logs server text file,
 * saves/loads serialized chat history (optional).
 *
 * Note: LOG_DIR is computed from the current working directory (user.dir)
 * so paths become absolute like:
 *   /home/shruvoru/java/proj4/src/chatapp/logs/
 */
public class Logger {
    public static class ChatMessage implements Serializable {
        private static final long serialVersionUID = 1L;
        public long timestamp;
        public String sender;
        public String content;
        public boolean isPrivate;
        public String recipient;
        public String type;
        public ChatMessage(long timestamp, String sender, String content, boolean isPrivate, String recipient, String type) {
            this.timestamp = timestamp;
            this.sender = sender;
            this.content = content;
            this.isPrivate = isPrivate;
            this.recipient = recipient;
            this.type = type;
        }
    }

    private static final String LOG_DIR;

    static {
        // compute LOG_DIR based on JVM working directory (project root)
        String projectRoot = System.getProperty("user.dir"); // e.g. /home/shruvoru/java/proj4
        LOG_DIR = projectRoot + File.separator + "src" + File.separator + "chatapp" + File.separator + "logs" + File.separator;

        // ensure required folders exist
        File dir = new File(LOG_DIR);
        if (!dir.exists()) dir.mkdirs();

        File filesDir = new File(LOG_DIR + "files/");
        if (!filesDir.exists()) filesDir.mkdirs();

        File historyDir = new File(LOG_DIR + "history/");
        if (!historyDir.exists()) historyDir.mkdirs();

        File downloads = new File(LOG_DIR + "downloads/");
        if (!downloads.exists()) downloads.mkdirs();

        File offline1 = new File(LOG_DIR + "offline_messages/");
        if (!offline1.exists()) offline1.mkdirs();

        File offline2 = new File(LOG_DIR + "offline_group_messages/");
        if (!offline2.exists()) offline2.mkdirs();
    }

    public static void logServerIfAllowed(String serverName, String message, boolean doSave) {
        if (!doSave) return;
        String filename = LOG_DIR + serverName + "_all_chat.txt";
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(filename, true))) {
            writer.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " - " + message + "\n");
        } catch (IOException e) {
            System.err.println("Server logging error: " + e.getMessage());
        }
    }

    /**
     * Save a chat message for a user/server (serialized list).
     * Note: keeps previous history by reading, appending, writing back.
     */
    public static void saveChatMessage(String serverName, String user, ChatMessage msg) {
        if (msg == null) return;
        File folder = new File(LOG_DIR + "history/");
        if (!folder.exists()) folder.mkdirs();
        File file = new File(folder, user + "_" + serverName + ".bin");
        List<ChatMessage> list = loadChatHistory(serverName, user);
        if (list == null) list = new ArrayList<>();
        list.add(msg);
        try (ObjectOutputStream oos = new ObjectOutputStream(new FileOutputStream(file))) {
            oos.writeObject(list);
        } catch (IOException e) {
            System.err.println("Error saving serialized history: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public static List<ChatMessage> loadChatHistory(String serverName, String user) {
        File file = new File(LOG_DIR + "history/" + user + "_" + serverName + ".bin");
        if (!file.exists()) return new ArrayList<>();
        try (ObjectInputStream ois = new ObjectInputStream(new FileInputStream(file))) {
            Object o = ois.readObject();
            if (o instanceof List) return (List<ChatMessage>) o;
        } catch (IOException | ClassNotFoundException e) {
            System.err.println("Error loading serialized history: " + e.getMessage());
        }
        return new ArrayList<>();
    }

    /**
     * Helper to expose the base logs directory if other code needs it.
     */
    public static String getLogDir() {
        return LOG_DIR;
    }
}

