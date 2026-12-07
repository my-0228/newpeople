package com.freshman.it;

import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * 极简假 SMTP 服务器：只为在测试中捕获程序真实发出的邮件。
 *
 * 为什么需要它：
 *  验证码功能的正确性（生成的码、有效期、一次性、限流）都依赖"程序确实把某封邮件发出去了"。
 *  用真实 QQ 邮箱测试会：① 每跑一次测试就真发一封邮件；② 无法读到验证码去断言；
 *  ③ 依赖网络与授权码，CI 上跑不了。
 *  用本地假 SMTP，可以把"程序发出的源码"完整捕获下来再断言，既不外发也不依赖网络。
 *
 * 实现：单连接、无 TLS（测试里配置 mail.smtp.ssl.enable=false），
 *      支持 AUTH LOGIN（接受任意凭据，因为这里只验证"邮件内容"而非认证）。
 */
public class FakeSmtpServer implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    /** 原始 MIME 报文（含头），用于解析出解码后的正文与主题 */
    private final List<String> rawMessages = Collections.synchronizedList(new ArrayList<>());
    private final List<String> receivedRecipients = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean running = true;
    private final Thread acceptThread;

    public FakeSmtpServer() throws IOException {
        serverSocket = new ServerSocket(0);   // 随机空闲端口
        acceptThread = new Thread(this::acceptLoop, "fake-smtp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                pool.submit(() -> handle(sock));
            } catch (IOException e) {
                if (running) {
                    System.err.println("[FakeSmtp] accept 失败：" + e.getMessage());
                }
                return;
            }
        }
    }

    /**
     * 全部已收到邮件的**解码后正文**（按到达顺序）。
     *
     * 必须解码而不是直接读 SMTP 原文：JavaMail 对含中文的正文会用
     * quoted-printable / base64 编码（例如"验证码"会变成 =E9=AA=8C=E8=AF=81=E7=A0=81），
     * 直接对原文做正则永远匹配不到验证码。
     */
    public List<String> bodies() {
        List<String> out = new ArrayList<>();
        for (String raw : rawMessages) {
            out.add(decodeBody(raw));
        }
        return out;
    }

    /** 解码后的主题列表 */
    public List<String> subjects() {
        List<String> out = new ArrayList<>();
        for (String raw : rawMessages) {
            out.add(decodeSubject(raw));
        }
        return out;
    }

    public List<String> recipients() {
        synchronized (receivedRecipients) {
            return new ArrayList<>(receivedRecipients);
        }
    }

    public int count() {
        return rawMessages.size();
    }

    /** 把原始 MIME 报文还原成 MimeMessage（不依赖 Session 的网络能力） */
    private MimeMessage parse(String raw) throws Exception {
        Session s = Session.getInstance(new Properties());
        return new MimeMessage(s, new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private String decodeBody(String raw) {
        try {
            MimeMessage m = parse(raw);
            Object content = m.getContent();
            return content == null ? "" : String.valueOf(content);
        } catch (Exception e) {
            // 解析失败时退回原文，便于排查
            return "(解析失败: " + e.getMessage() + ") " + raw;
        }
    }

    private String decodeSubject(String raw) {
        try {
            return String.valueOf(parse(raw).getSubject());
        } catch (Exception e) {
            return "(解析失败)";
        }
    }

    /** 等待直到收到 n 封邮件（或超时），用于消除异步发送的竞态 */
    public boolean awaitMessages(int n, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (rawMessages.size() >= n) {
                return true;
            }
            Thread.sleep(30);
        }
        return rawMessages.size() >= n;
    }

    /**
     * 从最近一封邮件里提取 6 位验证码。
     * 只认 "验证码：" 后面那一串，避免误取到邮件正文里的其它数字
     * （例如"5 分钟内有效"的 5）。
     */
    public String lastCode() {
        List<String> all = bodies();
        if (all.isEmpty()) {
            return null;
        }
        return extractCode(all.get(all.size() - 1));
    }

    public static String extractCode(String body) {
        if (body == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("验证码[：: ]\\s*(\\d{6})")
                .matcher(body);
        return m.find() ? m.group(1) : null;
    }

    // ==================== SMTP 协议实现 ====================

    private void handle(Socket sock) {
        try (sock;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(
                     new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))) {

            reply(out, "220 fake-smtp ready");

            String dataMode = null;      // 非 null 表示正在接收 DATA
            StringBuilder data = new StringBuilder();
            String currentRecipient = null;

            String line;
            while ((line = in.readLine()) != null) {
                if (dataMode != null) {
                    // DATA 阶段：以单独一行的 "." 结束
                    if (".".equals(line)) {
                        rawMessages.add(data.toString());
                        if (currentRecipient != null) {
                            receivedRecipients.add(currentRecipient);
                        }
                        data.setLength(0);
                        dataMode = null;
                        reply(out, "250 OK queued");
                    } else {
                        // SMTP 的 dot-stuffing：行首的 ".." 还原为 "."
                        data.append(line.startsWith("..") ? line.substring(1) : line).append('\n');
                    }
                    continue;
                }

                String cmd = line.toUpperCase(Locale.ROOT);
                if (cmd.startsWith("EHLO") || cmd.startsWith("HELO")) {
                    // 声明支持 AUTH LOGIN 与 8BITMIME
                    out.write("250-fake-smtp\r\n");
                    out.write("250-AUTH LOGIN PLAIN\r\n");
                    out.write("250-8BITMIME\r\n");
                    out.write("250 OK\r\n");
                    out.flush();
                } else if (cmd.startsWith("AUTH LOGIN")) {
                    reply(out, "334 VXNlcm5hbWU6");       // "Username:"
                    in.readLine();
                    reply(out, "334 UGFzc3dvcmQ6");       // "Password:"
                    in.readLine();
                    reply(out, "235 Authentication successful");
                } else if (cmd.startsWith("AUTH PLAIN")) {
                    reply(out, "235 Authentication successful");
                } else if (cmd.startsWith("MAIL FROM")) {
                    reply(out, "250 OK");
                } else if (cmd.startsWith("RCPT TO")) {
                    // 从 "RCPT TO:<a@b.com>" 里取出收件人
                    int lt = line.indexOf('<');
                    int gt = line.indexOf('>');
                    currentRecipient = (lt >= 0 && gt > lt) ? line.substring(lt + 1, gt) : null;
                    reply(out, "250 OK");
                } else if (cmd.startsWith("DATA")) {
                    dataMode = "DATA";
                    reply(out, "354 Start mail input; end with <CRLF>.<CRLF>");
                } else if (cmd.startsWith("QUIT")) {
                    reply(out, "221 Bye");
                    return;
                } else if (cmd.startsWith("RSET")) {
                    reply(out, "250 OK");
                } else {
                    reply(out, "250 OK");
                }
            }
        } catch (Exception e) {
            System.err.println("[FakeSmtp] 处理连接异常：" + e.getMessage());
        }
    }

    private static void reply(BufferedWriter out, String line) throws IOException {
        out.write(line + "\r\n");
        out.flush();
    }

    @Override
    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    /**
     * 造一个指向本假服务器的 JavaMailSender（明文、无 TLS）。
     * 供不启动 Spring 的纯单元测试直接使用。
     */
    public JavaMailSender mailSender(String username, String password) {
        JavaMailSenderImpl impl = new JavaMailSenderImpl();
        impl.setHost("127.0.0.1");
        impl.setPort(port());
        impl.setUsername(username);
        impl.setPassword(password);
        Properties p = impl.getJavaMailProperties();
        p.put("mail.transport.protocol", "smtp");
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.ssl.enable", "false");
        p.put("mail.smtp.starttls.enable", "false");
        impl.setJavaMailProperties(p);
        return impl;
    }

    /** 调试用：直接发一封测试邮件看能否被收到 */
    public static void main(String[] args) throws Exception {
        try (FakeSmtpServer s = new FakeSmtpServer()) {
            JavaMailSender sender = s.mailSender("tester", "secret");
            MimeMessage msg = sender.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(msg, false, StandardCharsets.UTF_8.name());
            h.setFrom("tester@example.com");
            h.setTo("to@example.com");
            h.setSubject("测试");
            h.setText("验证码：123456\n5 分钟内有效");
            sender.send(msg);
            s.awaitMessages(1, 3000);
            System.out.println("[FakeSmtp] 收到邮件数=" + s.count());
            System.out.println("[FakeSmtp] 收件人=" + s.recipients());
            System.out.println("[FakeSmtp] 提取验证码=" + s.lastCode());
        }
    }
}
