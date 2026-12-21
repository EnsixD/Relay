package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import org.json.JSONObject;

/** HTTP CONNECT and SOCKS5 on loopback. Never changes the device proxy. */
final class LocalProxy implements Closeable {
    private static final String LOCAL="127.0.0.1";
    private final ServerSocket server;
    private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
    private final ExecutorService pool=Executors.newCachedThreadPool();
    private final Semaphore slots=new Semaphore(48);
    private volatile JSONObject proxy;
    private volatile Routes routes;
    private final String secret;
    void configure(JSONObject p,Routes r){proxy=p;routes=r;}
    int port(){return server.getLocalPort();}
    String secret(){return secret;}

    LocalProxy(JSONObject p,Routes rules,int port,String token)throws IOException {
        proxy=p;routes=rules;secret=token;
        server=new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(LOCAL,port),32);
        pool.execute(()->{
            while(!server.isClosed())try{
                Socket client=server.accept();
                if(!slots.tryAcquire()){client.close();continue;}
                sockets.add(client);
                pool.execute(()->handle(client));
            }catch(IOException|RejectedExecutionException ex){break;}
        });
    }
    public void close(){
        try{server.close();}catch(IOException ignored){}
        for(Socket s:sockets)drop(s);
        pool.shutdownNow();
    }
    private void drop(Socket s){
        if(s==null)return;
        sockets.remove(s);
        try{s.close();}catch(IOException ignored){}
    }
    static String line(InputStream in)throws IOException{
        StringBuilder text=new StringBuilder();
        for(int i=0;i<8192;i++){
            int b=in.read();
            if(b<0)throw new EOFException();
            if(b==10)return text.toString();
            if(b!=13)text.append((char)b);
        }
        throw new IOException("Header too long");
    }
    static void headers(InputStream in)throws IOException{
        for(int i=0;i<100;i++)if(line(in).isEmpty())return;
        throw new IOException();
    }
    static void send(OutputStream out,String s)throws IOException{
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));out.flush();
    }
    static String address(DataInputStream d,int kind)throws IOException{
        int n=kind==1?4:kind==4?16:kind==3?d.readUnsignedByte():0;
        if(n==0)throw new IOException();
        byte[] raw=new byte[n];d.readFully(raw);
        return kind==3?new String(raw,StandardCharsets.US_ASCII):InetAddress.getByAddress(raw).getHostAddress();
    }
    private void handle(Socket client){
        Socket peer=null;
        try{
            client.setSoTimeout(15000);
            DataInputStream in=new DataInputStream(client.getInputStream());
            OutputStream out=client.getOutputStream();
            int first=in.read();
            boolean socks=first==5;
            String host;int port;
            if(socks){
                int n=in.readUnsignedByte();boolean auth=false;
                for(int i=0;i<n;i++)if(in.readUnsignedByte()==2)auth=true;
                if(!auth||secret.isEmpty()){out.write(new byte[]{5,-1});return;}
                out.write(new byte[]{5,2});
                if(in.read()!=1)return;
                String user=address(in,3),pass=address(in,3);
                if(!user.equals("relay")||!secret.equals(pass)){out.write(new byte[]{1,1});return;}
                out.write(new byte[]{1,0});
                if(in.read()!=5||in.read()!=1||in.read()!=0)return;
                host=address(in,in.read());port=in.readUnsignedShort();
            }else{
                if(first!='C')return;
                String[] parts=line(in).split(" ");
                if(parts.length!=3||!parts[0].equals("ONNECT"))return;
                headers(in);
                int pos=parts[1].lastIndexOf(':');
                host=parts[1].substring(0,pos);
                if(host.startsWith("[")&&host.endsWith("]"))host=host.substring(1,host.length()-1);
                port=Integer.parseInt(parts[1].substring(pos+1));
            }
            if(port<1||port>65535||host.length()>253||!host.matches("[A-Za-z0-9._:-]+"))return;
            peer=connect(host,port);
            if(socks)out.write(new byte[]{5,0,0,1,0,0,0,0,0,0});
            else send(out,"HTTP/1.1 200 Connection Established\r\n\r\n");
            client.setSoTimeout(0);peer.setSoTimeout(0);
            final Socket dest=peer;
            pool.execute(()->copy(client,dest));
            copy(peer,client);
        }catch(Exception ignored){
            // No fallback to a direct connection when the configured proxy fails.
        }finally{drop(client);drop(peer);slots.release();}
    }
    static void copy(Socket from,Socket to){
        try{
            byte[] buf=new byte[16384];
            InputStream in=from.getInputStream(); OutputStream out=to.getOutputStream();
            int count;while((count=in.read(buf))!=-1)out.write(buf,0,count);
            to.shutdownOutput();
        }catch(IOException e){try{to.close();}catch(IOException ignored){}}
    }
    private static SSLSocketFactory proxyFactory(JSONObject config)throws Exception{
        if(config.has("pin")){
            byte[] expected=Base64.getUrlDecoder().decode(config.getString("pin"));
            SSLContext context=SSLContext.getInstance("TLS");
            X509TrustManager pinned=new X509TrustManager(){
                public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[0];}
                public void checkClientTrusted(X509Certificate[] c,String a)throws CertificateException{throw new CertificateException();}
                public void checkServerTrusted(X509Certificate[] chain,String a)throws CertificateException{
                    if(chain==null||chain.length==0)throw new CertificateException();
                    chain[0].checkValidity();
                    try{
                        byte[] digest=MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                        if(!MessageDigest.isEqual(expected,digest))throw new CertificateException("Pin mismatch");
                    }catch(java.security.NoSuchAlgorithmException e){throw new CertificateException(e);}
                }
            };
            context.init(null,new TrustManager[]{pinned},null);
            return context.getSocketFactory();
        }
        if(!config.has("cert"))return (SSLSocketFactory)SSLSocketFactory.getDefault();
        byte[] der=Base64.getUrlDecoder().decode(config.getString("cert"));
        X509Certificate cert=(X509Certificate)CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        cert.checkValidity();
        KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null);
        trust.setCertificateEntry("relay",cert);
        TrustManagerFactory factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context=SSLContext.getInstance("TLS");
        context.init(null,factory.getTrustManagers(),null);
        return context.getSocketFactory();
    }
    static SSLSocket tls(Socket s,String host,int port,SSLSocketFactory factory)throws IOException{
        SSLSocket ssl=(SSLSocket)factory.createSocket(s,host,port,true);
        SSLParameters params=ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");ssl.setSSLParameters(params);
        ssl.setSoTimeout(12000);ssl.startHandshake();
        return ssl;
    }
    private Socket connect(String target,int port)throws Exception{
        JSONObject proxy=this.proxy;
        String route=routes.choose(target);
        if("block".equals(route))throw new IOException();
        boolean direct="direct".equals(route);
        String host=direct?target:proxy.getString("server");
        int remote=direct?port:proxy.getInt("server_port");
        Socket s=new Socket(Proxy.NO_PROXY);
        sockets.add(s);
        try{
            s.connect(new InetSocketAddress(host,remote),10000);s.setSoTimeout(12000);
            if(direct)return s;
            String scheme=proxy.getString("scheme");
            if(scheme.equals("https")){
                Socket ssl=tls(s,host,remote,proxyFactory(proxy));
                sockets.remove(s);s=ssl;sockets.add(s);
            }
            DataInputStream in=new DataInputStream(s.getInputStream());
            DataOutputStream out=new DataOutputStream(s.getOutputStream());
            String username=proxy.optString("username"),password=proxy.optString("password");
            if(scheme.equals("socks5")){
                boolean auth=!username.isEmpty();
                out.write(new byte[]{5,1,(byte)(auth?2:0)});
                if(in.read()!=5||in.read()!=(auth?2:0))throw new IOException();
                if(auth){
                    out.writeByte(1);
                    for(String x:new String[]{username,password}){
                        byte[] b=x.getBytes(StandardCharsets.UTF_8);
                        if(b.length>255)throw new IOException();out.writeByte(b.length);out.write(b);
                    }
                    if(in.read()!=1||in.read()!=0)throw new IOException();
                }
                out.write(new byte[]{5,1,0});
                if(target.contains(":")||target.matches("[0-9.]+")){
                    byte[] ip=InetAddress.getByName(target).getAddress();
                    out.writeByte(ip.length==4?1:4);out.write(ip);
                }else{out.writeByte(3);out.writeByte(target.length());out.writeBytes(target);}
                out.writeShort(port);
                if(in.read()!=5||in.read()!=0||in.read()!=0)throw new IOException();
                address(in,in.read());in.readUnsignedShort();
            }else{
                String hp=(target.contains(":")?"["+target+"]":target)+":"+port;
                String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
                send(out,"CONNECT "+hp+" HTTP/1.1\r\nHost: "+hp+"\r\n"+auth+"\r\n");
                String status=line(in);
                if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
                if(!status.matches("HTTP/1\\.[01] 200.*"))throw new IOException();
                headers(in);
            }
            return s;
        }catch(Exception ex){drop(s);throw ex;}
    }
    String check()throws Exception{
        try{return checkHost("api.ipify.org");}
        catch(SSLHandshakeException|ProtocolException e){throw e;}
        catch(IOException e){return checkHost("checkip.amazonaws.com");}
    }
    private String checkHost(String host)throws Exception{
        try(Socket plain=connect(host,443)){
            try(SSLSocket ssl=tls(plain,host,443,(SSLSocketFactory)SSLSocketFactory.getDefault())){
                send(ssl.getOutputStream(),"GET / HTTP/1.0\r\nHost: "+host+"\r\nConnection: close\r\n\r\n");
                InputStream in=ssl.getInputStream();
                String status=line(in);
                if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
                if(!status.matches("HTTP/1\\.[01] 200.*"))throw new IOException();
                headers(in);StringBuilder body=new StringBuilder();
                for(int b;(b=in.read())!=-1&&body.length()<64;)body.append((char)b);
                String ip=body.toString().trim();
                if(!ip.matches("[A-Fa-f0-9:.]{3,45}"))throw new IOException();
                return InetAddress.getByName(ip).getHostAddress();
            }finally{sockets.remove(plain);}
        }
    }
}
