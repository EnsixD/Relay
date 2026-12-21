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

/** HTTP, CONNECT and authenticated SOCKS5 on loopback. */
final class LocalProxy implements Closeable {
    private static final String LOCAL="127.0.0.1";
    private static final ConcurrentHashMap<String,SSLSocketFactory> TLS_CACHE=new ConcurrentHashMap<>();
    private final ServerSocket server;
    private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
    private final ExecutorService pool=Executors.newCachedThreadPool();
    private final Semaphore slots=new Semaphore(96);
    private JSONObject tlsConfig;
    private SSLSocketFactory tlsFactory;
    private synchronized SSLSocketFactory factory(JSONObject config)throws Exception{
        if(tlsConfig!=config){
            String key=config.has("pin")?"pin:"+config.getString("pin"):config.has("cert")?"cert:"+config.getString("cert"):"default";
            SSLSocketFactory cached=TLS_CACHE.get(key);
            if(cached==null){
                cached=proxyFactory(config);
                if(TLS_CACHE.size()<8)TLS_CACHE.put(key,cached);
            }
            tlsFactory=cached;
            tlsConfig=config;
        }
        return tlsFactory;
    }
    private volatile JSONObject proxy;
    private volatile Routes routes;
    private volatile Socket checkSocket;
    private volatile long lastRttMs;
    private final String secret;
    static final class CheckResult {
        final String ip;
        final long ms;
        CheckResult(String ip,long ms){this.ip=ip;this.ms=ms;}
    }
    void abortCheck(){
        Socket s=checkSocket;
        checkSocket=null;
        if(s!=null)drop(s);
    }
    void configure(JSONObject p,Routes r){
        boolean changed=proxy!=p;
        proxy=p;routes=r;
        if(changed)resetConnections();
    }
    void resetConnections(){
        for(Socket s:sockets)drop(s);
    }
    int port(){return server.getLocalPort();}

    LocalProxy(JSONObject p,Routes rules,int port,String token)throws IOException {
        proxy=p;routes=rules;secret=token;
        server=new ServerSocket();
        server.setReuseAddress(true);
        try{server.bind(new InetSocketAddress(LOCAL,port),96);}
        catch(IOException e){server.close();pool.shutdownNow();throw e;}
        pool.execute(()->{
            while(!server.isClosed())try{
                Socket client=server.accept();
                if(!slots.tryAcquire()){client.close();continue;}
                sockets.add(client);
                try{pool.execute(()->handle(client));}
                catch(RejectedExecutionException closed){drop(client);slots.release();break;}
            }catch(IOException|RejectedExecutionException ex){break;}
        });
    }
    public void close(){
        try{server.close();}catch(IOException ignored){}
        resetConnections();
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
            client.setTcpNoDelay(true);
            client.setSoTimeout(15000);
            DataInputStream in=new DataInputStream(client.getInputStream());
            OutputStream out=client.getOutputStream();
            int first=in.read();
            boolean socks=first==5;
            String host;int port;
            String httpRequest=null;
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
                if(first<0)return;
                String[] parts=((char)first+line(in)).split(" ");
                if(parts.length!=3||!parts[0].matches("[A-Z]+")||!parts[2].matches("HTTP/1\\.[01]"))return;
                if(parts[0].equals("CONNECT")){
                    headers(in);
                    int pos=parts[1].lastIndexOf(':');
                    host=parts[1].substring(0,pos);
                    port=Integer.parseInt(parts[1].substring(pos+1));
                }else{
                    URI target=new URI(parts[1]);
                    if(!"http".equalsIgnoreCase(target.getScheme())||target.getRawUserInfo()!=null||
                            target.getRawFragment()!=null||target.getHost()==null)return;
                    host=target.getHost();port=target.getPort()==-1?80:target.getPort();
                    String path=target.getRawPath();
                    if(path.isEmpty())path="/";
                    if(target.getRawQuery()!=null)path+="?"+target.getRawQuery();
                    StringBuilder request=new StringBuilder(parts[0]+" "+path+" "+parts[2]+"\r\nHost: "+target.getRawAuthority()+"\r\n");
                    for(int i=0;;i++){
                        String field=line(in);
                        if(field.isEmpty())break;
                        if(i>=100||request.length()>65536)return;
                        int k=field.indexOf(':');
                        if(k<1)return;
                        String key=field.substring(0,k).toLowerCase(Locale.ROOT);
                        if(!key.equals(key.trim()))return;
                        if(!key.equals("host")&&!key.startsWith("proxy-")&&!key.equals("connection")&&!key.equals("keep-alive"))
                            request.append(field).append("\r\n");
                    }
                    httpRequest=request.append("Connection: close\r\n\r\n").toString();
                }
                if(host.startsWith("[")&&host.endsWith("]"))host=host.substring(1,host.length()-1);
            }
            if(port<1||port>65535||host.length()>253||!host.matches("[A-Za-z0-9._:-]+"))return;
            if(port==port()&&(host.equals(LOCAL)||host.equalsIgnoreCase("localhost")||host.equals("::1")))return;
            try{peer=connect(host,port);}
            catch(Exception unavailable){
                if(socks)out.write(new byte[]{5,5,0,1,0,0,0,0,0,0});
                else send(out,"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            if(socks)out.write(new byte[]{5,0,0,1,0,0,0,0,0,0});
            else if(httpRequest!=null)send(peer.getOutputStream(),httpRequest);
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
            configureSessions(context);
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
        configureSessions(context);
        return context.getSocketFactory();
    }
    private static void configureSessions(SSLContext context){
        SSLSessionContext sc=context.getClientSessionContext();
        if(sc!=null){
            sc.setSessionCacheSize(64);
            sc.setSessionTimeout(3600);
        }
    }
    static SSLSocket tls(Socket s,String host,int port,SSLSocketFactory factory)throws IOException{
        return tls(s,host,port,factory,12000);
    }
    static SSLSocket tls(Socket s,String host,int port,SSLSocketFactory factory,int timeoutMs)throws IOException{
        SSLSocket ssl=(SSLSocket)factory.createSocket(s,host,port,true);
        SSLParameters params=ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");ssl.setSSLParameters(params);
        ssl.setSoTimeout(timeoutMs);ssl.startHandshake();
        return ssl;
    }
    private Socket connect(String target,int port)throws Exception{
        return connect(target,port,10000,12000,false);
    }
    private Socket connect(String target,int port,int connectMs,int readMs,boolean isCheck)throws Exception{
        JSONObject proxy=this.proxy;
        String route=routes.choose(target);
        if("block".equals(route))throw new IOException();
        boolean direct="direct".equals(route);
        String host=direct?target:proxy.getString("server");
        int remote=direct?port:proxy.getInt("server_port");
        Socket s=new Socket(Proxy.NO_PROXY);
        sockets.add(s);
        if(isCheck)checkSocket=s;
        try{
            s.setTcpNoDelay(true);s.setKeepAlive(true);
            s.connect(new InetSocketAddress(host,remote),connectMs);s.setSoTimeout(readMs);
            if(direct)return s;
            String scheme=proxy.getString("scheme");
            if(scheme.equals("https")){
                Socket ssl=tls(s,host,remote,factory(proxy),readMs);
                sockets.remove(s);s=ssl;sockets.add(s);
                if(isCheck)checkSocket=s;
            }
            DataInputStream in=new DataInputStream(s.getInputStream());
            DataOutputStream out=new DataOutputStream(s.getOutputStream());
            String username=proxy.optString("username"),password=proxy.optString("password");
            if(scheme.equals("socks5")){
                boolean auth=!username.isEmpty();
                out.write(new byte[]{5,1,(byte)(auth?2:0)});
                if(in.read()!=5||in.read()!=(auth?2:0))throw new ProtocolException("407");
                if(auth){
                    out.writeByte(1);
                    for(String x:new String[]{username,password}){
                        byte[] b=x.getBytes(StandardCharsets.UTF_8);
                        if(b.length>255)throw new IOException();out.writeByte(b.length);out.write(b);
                    }
                    if(in.read()!=1||in.read()!=0)throw new ProtocolException("407");
                }
                long rttStart=isCheck?System.nanoTime():0L;
                out.write(new byte[]{5,1,0});
                if(target.contains(":")||target.matches("[0-9.]+")){
                    byte[] ip=InetAddress.getByName(target).getAddress();
                    out.writeByte(ip.length==4?1:4);out.write(ip);
                }else{out.writeByte(3);out.writeByte(target.length());out.writeBytes(target);}
                out.writeShort(port);
                if(in.read()!=5||in.read()!=0||in.read()!=0)throw new IOException();
                address(in,in.read());in.readUnsignedShort();
                if(isCheck)lastRttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
            }else{
                long rttStart=isCheck?System.nanoTime():0L;
                String hp=(target.contains(":")?"["+target+"]":target)+":"+port;
                String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
                send(out,"CONNECT "+hp+" HTTP/1.1\r\nHost: "+hp+"\r\n"+auth+"\r\n");
                String status=line(in);
                if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
                if(!status.matches("HTTP/1\\.[01] 200.*"))throw new IOException();
                headers(in);
                if(isCheck)lastRttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
            }
            return s;
        }catch(Exception ex){
            if(isCheck)checkSocket=null;
            drop(s);
            throw ex;
        }
    }
    private static final class CheckTargetException extends IOException {
        CheckTargetException(Throwable cause){super(cause);}
        CheckTargetException(){}
    }
    CheckResult check()throws Exception{
        try{return checkHost("api.ipify.org");}
        catch(CheckTargetException e){return checkHost("checkip.amazonaws.com");}
    }
    private static String readIpBody(InputStream in)throws IOException{
        headers(in);
        StringBuilder body=new StringBuilder();
        for(int b;(b=in.read())!=-1&&body.length()<64;){
            if((b=='\n'||b=='\r')&&body.length()>0)break;
            body.append((char)b);
        }
        String ip=body.toString().trim();
        if(!ip.matches("[A-Fa-f0-9:.]{3,45}"))throw new CheckTargetException();
        return InetAddress.getByName(ip).getHostAddress();
    }
    private CheckResult checkHost(String host)throws Exception{
        JSONObject p=this.proxy;
        String scheme=p.getString("scheme");
        if("http".equals(scheme)||"https".equals(scheme)){
            // Use single-layer HTTP inside the proxy connection (TLS-pinned for https://)
            // to avoid nested SSLSocket deadlocks on Android Conscrypt and cut check latency.
            String server=p.getString("server");
            int remote=p.getInt("server_port");
            String username=p.optString("username"),password=p.optString("password");
            Socket s=new Socket(Proxy.NO_PROXY);
            sockets.add(s);
            checkSocket=s;
            try{
                s.setTcpNoDelay(true);s.setKeepAlive(true);
                s.connect(new InetSocketAddress(server,remote),6000);
                s.setSoTimeout(7000);
                if("https".equals(scheme)){
                    Socket ssl=tls(s,server,remote,factory(p),7000);
                    sockets.remove(s);s=ssl;sockets.add(s);
                    checkSocket=s;
                }
                String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
                OutputStream out=s.getOutputStream();
                InputStream in=new BufferedInputStream(s.getInputStream(),8192);
                long rttStart=System.nanoTime();
                send(out,"GET http://"+host+"/ HTTP/1.1\r\nHost: "+host+"\r\n"+auth+"Connection: close\r\n\r\n");
                String status=line(in);
                long rttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
                if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
                if(status.matches("HTTP/1\\.[01] 200.*")){
                    return new CheckResult(readIpBody(in),rttMs);
                }
                if(!status.matches("HTTP/1\\.[01] (400|405|501).*"))throw new CheckTargetException();
            }finally{
                checkSocket=null;
                drop(s);
            }
        }
        try(Socket plain=connect(host,80,6000,7000,true)){
            OutputStream out=plain.getOutputStream();
            InputStream in=new BufferedInputStream(plain.getInputStream(),8192);
            send(out,"GET / HTTP/1.0\r\nHost: "+host+"\r\nConnection: close\r\n\r\n");
            String status=line(in);
            if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
            if(!status.matches("HTTP/1\\.[01] 200.*"))throw new CheckTargetException();
            return new CheckResult(readIpBody(in),lastRttMs);
        }finally{
            checkSocket=null;
        }
    }
}
