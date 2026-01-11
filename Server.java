package chatapp.server;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;

public class Server {
    private String serverName;
    private int port;
    private int maxClients;
    private CopyOnWriteArrayList<ClientHandler> clients;
    private ServerSocket serverSocket;

    public Server(String serverName, int port, int maxClients) {
        this.serverName = serverName;
        this.port = port;
        this.maxClients = maxClients;
        clients = new CopyOnWriteArrayList<>();
    }

    public void start() {
        try {
            serverSocket = new ServerSocket(port);
            System.out.println("Server " + serverName + " started on port " + port + " (maxClients=" + maxClients + ")");
            while (true) {
                Socket socket = serverSocket.accept();
                if (clients.size() >= maxClients) {
                    try (PrintWriter p = new PrintWriter(socket.getOutputStream(), true)) {
                        p.println("SERVER_FULL");
                    } catch (IOException ignored) {}
                    socket.close();
                    continue;
                }
                ClientHandler handler = new ClientHandler(socket, clients, serverName);
                clients.add(handler);
                new Thread(handler).start();
            }
        } catch (IOException e) {
            System.err.println("Server error on " + serverName + ": " + e.getMessage());
        } finally {
            try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        }
    }

    public static void main(String[] args) {
        // Personal server: small capacity (private chats)
        new Thread(() -> new Server("PersonalServer", 1234, 2).start()).start();
        // Group server: larger capacity (group chats)
        new Thread(() -> new Server("GroupServer", 2345, 20).start()).start();
    }
}

