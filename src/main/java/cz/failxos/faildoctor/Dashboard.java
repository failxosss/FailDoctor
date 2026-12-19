package cz.failxos.faildoctor;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

final class Dashboard implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService pool;
    private final byte[] expected;
    Dashboard(int port,Path directory,Supplier<String> page)throws IOException{
        Files.createDirectories(directory);
        Path tokenFile=directory.resolve("dashboard-password.txt");
        String token;
        if(Files.exists(tokenFile)){
            if(Files.size(tokenFile)>256)throw new IOException("Invalid dashboard password file");
            token=Files.readString(tokenFile).trim();
            if(!token.matches("[A-Za-z0-9_-]{32,100}"))throw new IOException("Invalid dashboard password file");
        }else{
            byte[] secret=new byte[32];new SecureRandom().nextBytes(secret);
            token=Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            try{Files.createFile(tokenFile,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));}
            catch(UnsupportedOperationException ex){Files.createFile(tokenFile);}
            Files.writeString(tokenFile,token+"\n",StandardOpenOption.WRITE);
        }
        expected=("Basic "+Base64.getEncoder().encodeToString(("admin:"+token).getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),16);
        pool=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,"FailDoctor-Web");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(pool);
        server.createContext("/",exchange->{
            try(exchange){
                var h=exchange.getResponseHeaders();
                h.set("Cache-Control","no-store");h.set("X-Content-Type-Options","nosniff");
                h.set("X-Frame-Options","DENY");h.set("Referrer-Policy","no-referrer");
                h.set("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
                if(!exchange.getRequestMethod().equals("GET")){exchange.sendResponseHeaders(405,-1);return;}
                String auth=exchange.getRequestHeaders().getFirst("Authorization");
                if(auth==null||auth.length()>256||!MessageDigest.isEqual(expected,auth.getBytes(StandardCharsets.UTF_8))){
                    h.set("WWW-Authenticate","Basic realm=\"FailDoctor\"");exchange.sendResponseHeaders(401,-1);return;
                }
                if(!exchange.getRequestURI().getPath().equals("/")){exchange.sendResponseHeaders(404,-1);return;}
                byte[] bytes=page.get().getBytes(StandardCharsets.UTF_8);
                h.set("Content-Type","text/html; charset=UTF-8");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
            }catch(RuntimeException ignored){}
        });
        server.start();
    }
    static String esc(String s){return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");}
    @Override public void close(){server.stop(0);pool.shutdownNow();}
}
