package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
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
    private static final ConcurrentHashMap<String,SSLContext> TLS_CACHE=new ConcurrentHashMap<>();
    private final ServerSocket server;
    private final boolean cachedHttp;
    private final File executable;
    private NativeCore core;
    private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
    private final Set<Socket> checkSockets=ConcurrentHashMap.newKeySet();
    private final ExecutorService pool=Executors.newCachedThreadPool();
    private final Semaphore slots=new Semaphore(256);
    private JSONObject tlsConfig;
    private SSLContext tlsCtx;
    private synchronized SSLContext tlsContext(JSONObject config)throws Exception{
        if(tlsConfig!=config){
            String key=config.has("pin")?"pin:"+config.getString("pin"):config.has("cert")?"cert:"+config.getString("cert"):"default";
            SSLContext cached=TLS_CACHE.get(key);
            if(cached==null){
                cached=proxyContext(config);
                if(TLS_CACHE.size()<8)TLS_CACHE.put(key,cached);
            }
            tlsCtx=cached;
            tlsConfig=config;
        }
        return tlsCtx;
    }
    private static boolean isPinned(JSONObject config){
        return config.has("pin")||config.has("cert");
    }
    private static final class WarmTls {
        final Socket socket;
        final long createdNanos;
        WarmTls(Socket s){this.socket=s;this.createdNanos=System.nanoTime();}
        boolean fresh(){return (System.nanoTime()-createdNanos)<12_000_000_000L&&!socket.isClosed();}
    }
    private volatile JSONObject proxy;
    private volatile Routes routes;
    private volatile int preferredTier=SplitTlsSocket.MODE_TLS13_REC5_SPRINT_90;
    private volatile boolean tierLocked;
    private static final int MUX_POOL_SIZE=4;
    private final Object raceGate=new Object();
    private CountDownLatch activeRace;
    private final Object muxLock=new Object();
    private final List<MuxClient> muxLanes=new ArrayList<>();
    private CountDownLatch muxDialLatch;
    private final AtomicInteger muxLaneFilling=new AtomicInteger();
    private volatile boolean muxUnsupported;
    private final Object warmLock=new Object();
    private final ArrayDeque<WarmTls> warmPool=new ArrayDeque<>();
    private final AtomicInteger warmFilling=new AtomicInteger();
    private volatile boolean checkAborted;
    private volatile long lastRttMs;
    private final String secret;
    static final class CheckResult {
        final String ip;
        final long ms;
        CheckResult(String ip,long ms){this.ip=ip;this.ms=ms;}
    }
    void abortCheck(){
        checkAborted=true;
        for(Socket s:checkSockets)drop(s);
        checkSockets.clear();
    }
    synchronized void configure(JSONObject p,Routes r){
        boolean changed=proxy!=p;
        proxy=p;routes=r;
        if(changed){
            tierLocked=false;
            muxUnsupported=false;
            resetConnections();
        }
    }
    // On re-import the listener must keep the port already used by the OS and Telegram.
    // Only the private, short-lived test listener can hand off its checked child.
    synchronized void takeWarmCore(LocalProxy trial){
        if(core!=null||server.isClosed()||trial==this)return;
        synchronized(trial){
            if(proxy==trial.proxy&&trial.core!=null&&trial.core.alive()){
                core=trial.core;
                trial.core=null;
            }
        }
    }
    synchronized void resetConnections(){
        if(core!=null){core.close();core=null;}
        closeMux();
        clearWarmPool();
        for(Socket s:sockets)drop(s);
    }
    synchronized void networkChanged(){
        // A network notification is not proof of failure. Keep active direct
        // and proxied streams, and only discard unused preconnected sockets.
        if(core!=null&&!core.networkChanged()){
            core.close();
            core=null;
        }
        clearWarmPool();
    }
    private void closeMux(){
        List<MuxClient> old;
        synchronized(muxLock){
            old=new ArrayList<>(muxLanes);
            muxLanes.clear();
        }
        for(MuxClient c:old)c.close();
    }
    private MuxClient pickBestMuxLaneLocked(){
        MuxClient best=null;
        long bestScore=Long.MAX_VALUE;
        for(Iterator<MuxClient> it=muxLanes.iterator();it.hasNext();){
            MuxClient c=it.next();
            if(c==null||!c.isAlive()){
                it.remove();
                continue;
            }
            long sc=c.loadScore();
            if(best==null||sc<bestScore){
                best=c;
                bestScore=sc;
            }
        }
        return best;
    }
    private void scheduleMuxLaneWarm(JSONObject p,String host,int remote){
        if(muxUnsupported||!tierLocked||!"https".equals(p.optString("scheme"))||server.isClosed())return;
        if(muxLaneFilling.incrementAndGet()>1){muxLaneFilling.decrementAndGet();return;}
        try{
            pool.execute(()->{
                try{
                    int have;
                    synchronized(muxLock){pickBestMuxLaneLocked();have=muxLanes.size();}
                    if(have>=MUX_POOL_SIZE||this.proxy!=p||server.isClosed())return;
                    if(have>=2)Thread.sleep(250);
                    MuxClient mc=dialOneMuxLane(p,host,remote,false);
                    if(mc==null)return;
                    synchronized(muxLock){
                        pickBestMuxLaneLocked();
                        if(muxLanes.size()<MUX_POOL_SIZE&&this.proxy==p&&!server.isClosed()){
                            muxLanes.add(mc);
                            mc=null;
                        }
                    }
                    if(mc!=null)mc.close();
                }catch(Exception ignored){
                }finally{muxLaneFilling.decrementAndGet();}
            });
        }catch(RejectedExecutionException e){
            muxLaneFilling.decrementAndGet();
        }
    }
    private void clearWarmPool(){
        List<Socket> stale=new ArrayList<>();
        synchronized(warmLock){
            while(!warmPool.isEmpty())stale.add(warmPool.pollLast().socket);
        }
        for(Socket s:stale)drop(s);
    }
    private Socket popWarmTls(){
        synchronized(warmLock){
            while(!warmPool.isEmpty()){
                WarmTls w=warmPool.pollLast();
                if(w.fresh())return w.socket;
                drop(w.socket);
            }
        }
        return null;
    }
    private void pushWarmTls(Socket s){
        List<Socket> stale=new ArrayList<>();
        boolean kept=false;
        synchronized(warmLock){
            while(!warmPool.isEmpty()&&!warmPool.peekFirst().fresh())stale.add(warmPool.pollFirst().socket);
            if(warmPool.size()<2){
                warmPool.addLast(new WarmTls(s));
                kept=true;
            }
        }
        for(Socket old:stale)drop(old);
        if(!kept)drop(s);
    }
    private void scheduleWarmRefill(JSONObject p,String host,int remote){
        if(!tierLocked||!"https".equals(p.optString("scheme"))||server.isClosed())return;
        int need;
        synchronized(warmLock){need=2-warmPool.size();}
        if(need<=0)return;
        for(int i=0;i<need;i++){
            if(warmFilling.incrementAndGet()>2){warmFilling.decrementAndGet();return;}
            try{
                pool.execute(()->{
                    try{
                        if(!tierLocked||this.proxy!=p)return;
                        Socket s=dialHedgedTls(p,host,remote,preferredTier,false);
                        if(s!=null&&this.proxy==p&&!server.isClosed())pushWarmTls(s);
                        else if(s!=null)drop(s);
                    }catch(Exception ignored){
                    }finally{warmFilling.decrementAndGet();}
                });
            }catch(RejectedExecutionException e){
                warmFilling.decrementAndGet();
                break;
            }
        }
    }
    int port(){return server.getLocalPort();}

    LocalProxy(JSONObject p,Routes rules,int port,String token,String nativeLibraryDir)throws IOException {
        this(p,rules,port,token,nativeLibraryDir,false);
    }

    static LocalProxy forCachedHttp(int port)throws IOException {
        if(port<1||port>65535)throw new IllegalArgumentException("Invalid cached port");
        return new LocalProxy(null,null,port,"",null,true);
    }

    private LocalProxy(JSONObject p,Routes rules,int port,String token,String nativeLibraryDir,boolean cached)throws IOException {
        cachedHttp=cached;
        executable=nativeLibraryDir==null?null:new File(nativeLibraryDir,"librelaynet.so");
        proxy=p;routes=rules;secret=token;
        server=new ServerSocket();
        server.setReuseAddress(true);
        try{server.bind(new InetSocketAddress(LOCAL,port),128);}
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
        checkSockets.remove(s);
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
            // Read headers in blocks. Keep this same reader for pipelined
            // request bodies and TLS bytes already read after CONNECT.
            DataInputStream in=new DataInputStream(new BufferedInputStream(client.getInputStream(),8192));
            OutputStream out=client.getOutputStream();
            int first=in.read();
            boolean socks=first==5;
            if(cachedHttp&&socks)return;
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
            try{peer=cachedHttp?connectPublic(host,port):connect(host,port);}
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
            pool.execute(()->copy(in,dest));
            copy(peer.getInputStream(),client);
        }catch(Exception ignored){
            // No fallback to a direct connection when the configured proxy fails.
        }finally{drop(client);drop(peer);slots.release();}
    }
    private static void copy(InputStream in,Socket to){
        try{
            byte[] buf=new byte[32768];
            OutputStream out=to.getOutputStream();
            int count;while((count=in.read(buf))!=-1)out.write(buf,0,count);
            to.shutdownOutput();
        }catch(IOException e){try{to.close();}catch(IOException ignored){}}
    }
    private static SSLContext proxyContext(JSONObject config)throws Exception{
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
            return context;
        }
        if(!config.has("cert"))return SSLContext.getDefault();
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
        return context;
    }
    private static void configureSessions(SSLContext context){
        SSLSessionContext sc=context.getClientSessionContext();
        if(sc!=null){
            sc.setSessionCacheSize(128);
            sc.setSessionTimeout(3600);
        }
    }
    private int[] tierOrder(boolean pinned,String host){
        int[] base={
            SplitTlsSocket.MODE_TLS13_REC5_SPRINT_90,
            SplitTlsSocket.MODE_TLS13_INTACT_SPRINT,
            SplitTlsSocket.MODE_TLS13_REC5_SPRINT_180,
            SplitTlsSocket.MODE_TLS12_REC5_BEGET,
            SplitTlsSocket.MODE_TLS13_MIDSNI_SPRINT,
            SplitTlsSocket.MODE_TLS12_MIDSNI_TIMEWEB,
            SplitTlsSocket.MODE_TLS12_TCP3_FOTA,
            SplitTlsSocket.MODE_TLS13_REC5_PLAIN
        };
        int[] out=new int[SplitTlsSocket.MODE_COUNT];
        int n=0;
        int pref=preferredTier;
        if(pref>=0&&pref<SplitTlsSocket.MODE_COUNT&&SplitTlsSocket.isModeApplicable(pref,pinned,host)){
            out[n++]=pref;
        }
        for(int m:base){
            if(m==pref)continue;
            if(SplitTlsSocket.isModeApplicable(m,pinned,host))out[n++]=m;
        }
        return Arrays.copyOf(out,n);
    }
    private static boolean isFatalHandshakeError(Throwable ex){
        for(Throwable cur=ex;cur!=null;cur=cur.getCause()){
            if(cur instanceof ProtocolException)return true;
            if(cur instanceof CertificateException)return true;
            if(cur instanceof SSLPeerUnverifiedException)return true;
        }
        return false;
    }
    static boolean publicAddress(InetAddress address){
        if(address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()||
                address.isSiteLocalAddress()||address.isMulticastAddress())return false;
        byte[] ip=address.getAddress();
        if(ip.length==16)return (ip[0]&0xe0)==0x20;
        int first=ip[0]&255,second=ip[1]&255;
        return first!=0&&first<224&&!(first==100&&second>=64&&second<128);
    }

    // Use Android's resolver and connect to the validated literal. The static
    // native child does not have access to Android's per-network DNS service.
    private Socket connectPublic(String host,int port)throws IOException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        for(InetAddress address:InetAddress.getAllByName(host)){
            if(!publicAddress(address))continue;
            long left=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
            if(left<=0||server.isClosed())break;
            try{return openRaw(address.getHostAddress(),port,(int)Math.min(left,2000),9000,false,null);}
            catch(IOException unavailable){/* Try the next public address within the same budget. */}
        }
        throw new ConnectException("No reachable public address");
    }

    private Socket openRaw(String host,int port,int connectMs,int readMs,boolean isCheck,Set<Socket> raceTrack)throws IOException{
        if(isCheck&&checkAborted)throw new IOException("aborted");
        Socket s=new Socket(Proxy.NO_PROXY);
        sockets.add(s);
        if(isCheck)checkSockets.add(s);
        if(raceTrack!=null)raceTrack.add(s);
        try{
            if(server.isClosed())throw new SocketException("Listener closed");
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            try{s.setSendBufferSize(131072);s.setReceiveBufferSize(131072);}catch(SocketException ignored){}
            s.connect(new InetSocketAddress(host,port),connectMs);
            s.setSoTimeout(readMs);
            return s;
        }catch(IOException ex){
            if(raceTrack!=null)raceTrack.remove(s);
            drop(s);
            throw ex;
        }
    }
    private Socket openTlsOnly(JSONObject proxy,String host,int remote,int tier,int extraDelayMs,
            int connectMs,int readMs,boolean isCheck,Set<Socket> raceTrack)throws Exception{
        Socket s=openRaw(host,remote,connectMs,readMs,isCheck,raceTrack);
        try{
            Socket ssl=new SplitTlsSocket(s,tlsContext(proxy),host,remote,isPinned(proxy),tier,readMs,extraDelayMs);
            sockets.remove(s);checkSockets.remove(s);
            if(raceTrack!=null)raceTrack.remove(s);
            s=ssl;
            sockets.add(s);
            if(isCheck)checkSockets.add(s);
            if(raceTrack!=null)raceTrack.add(s);
            return s;
        }catch(Exception ex){
            if(raceTrack!=null)raceTrack.remove(s);
            drop(s);
            throw ex;
        }
    }
    private Socket sendHttpsConnect(Socket s,JSONObject proxy,String target,int port,int readMs,boolean isCheck)throws Exception{
        s.setSoTimeout(readMs);
        DataInputStream in=new DataInputStream(s.getInputStream());
        DataOutputStream out=new DataOutputStream(s.getOutputStream());
        String username=proxy.optString("username"),password=proxy.optString("password");
        long rttStart=isCheck?System.nanoTime():0L;
        String hp=(target.contains(":")?"["+target+"]":target)+":"+port;
        String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
        send(out,"CONNECT "+hp+" HTTP/1.1\r\nHost: "+hp+"\r\n"+auth+"\r\n");
        String status=line(in);
        if(status.contains(" 407 "))throw new java.net.ProtocolException("407");
        if(!status.matches("HTTP/1\\.[01] 200.*"))throw new IOException();
        headers(in);
        if(isCheck)lastRttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
        return s;
    }
    private Socket dialHedgedTls(JSONObject proxy,String host,int remote,int prefTier,boolean isCheck)throws Exception{
        boolean pinned=isPinned(proxy);
        int[] all=tierOrder(pinned,host);
        int altTier=all.length>1?all[1]:prefTier;
        int[][] plan={{0,prefTier,0},{850,prefTier,60},{1700,altTier,0}};
        CountDownLatch done=new CountDownLatch(1);
        AtomicReference<Socket> winner=new AtomicReference<>();
        AtomicReference<Exception> fatal=new AtomicReference<>();
        AtomicReference<Exception> lastErr=new AtomicReference<>();
        AtomicInteger remaining=new AtomicInteger(plan.length);
        Set<Socket> raceSockets=ConcurrentHashMap.newKeySet();
        List<Future<?>> futures=new ArrayList<>(plan.length);
        for(int[] step:plan){
            final int stagger=step[0],tier=step[1],extra=step[2];
            futures.add(pool.submit(()->{
                try{
                    if(stagger>0&&done.await(stagger,TimeUnit.MILLISECONDS))return;
                    if(done.getCount()==0||(isCheck&&checkAborted))return;
                    Socket s=openTlsOnly(proxy,host,remote,tier,extra,3500,3400+extra,isCheck,raceSockets);
                    if(winner.compareAndSet(null,s)){
                        raceSockets.remove(s);
                        preferredTier=tier;
                        tierLocked=true;
                        done.countDown();
                    }else{
                        raceSockets.remove(s);
                        drop(s);
                    }
                }catch(Exception ex){
                    lastErr.set(ex);
                    if(isFatalHandshakeError(ex)){
                        fatal.compareAndSet(null,ex);
                        done.countDown();
                    }
                }finally{
                    if(remaining.decrementAndGet()==0)done.countDown();
                }
            }));
        }
        try{done.await(6200,TimeUnit.MILLISECONDS);}
        finally{
            for(Future<?> f:futures)f.cancel(true);
            Socket w=winner.get();
            for(Socket rs:raceSockets)if(rs!=w)drop(rs);
            raceSockets.clear();
        }
        if(winner.get()!=null)return winner.get();
        if(fatal.get()!=null)throw fatal.get();
        Exception ex=lastErr.get();
        throw ex!=null?ex:new SocketTimeoutException("Hedged TLS failed");
    }
    private Socket dialDiscoveryTls(JSONObject proxy,String host,int remote,boolean isCheck)throws Exception{
        boolean pinned=isPinned(proxy);
        int[] tiers=tierOrder(pinned,host);
        if(tiers.length==0)throw new SocketTimeoutException("Proxy handshake failed");
        Exception lastErrFinal=null;
        for(int round=0;round<2;round++){
            if(isCheck&&checkAborted)throw new IOException("aborted");
            final int extra=round*45;
            CountDownLatch done=new CountDownLatch(1);
            AtomicReference<Socket> winner=new AtomicReference<>();
            AtomicReference<Exception> fatal=new AtomicReference<>();
            AtomicReference<Exception> lastErr=new AtomicReference<>();
            AtomicInteger remaining=new AtomicInteger(tiers.length);
            Set<Socket> raceSockets=ConcurrentHashMap.newKeySet();
            List<Future<?>> futures=new ArrayList<>(tiers.length);
            for(int i=0;i<tiers.length;i++){
                final int idx=i;
                final int tier=tiers[i];
                futures.add(pool.submit(()->{
                    try{
                        if(idx>0){
                            long waitMs=idx==1?50L:(idx-1)*280L;
                            if(done.await(waitMs,TimeUnit.MILLISECONDS))return;
                        }
                        if(done.getCount()==0||(isCheck&&checkAborted))return;
                        Socket s=openTlsOnly(proxy,host,remote,tier,extra,3500,3400+extra,isCheck,raceSockets);
                        if(winner.compareAndSet(null,s)){
                            raceSockets.remove(s);
                            preferredTier=tier;
                            tierLocked=true;
                            done.countDown();
                        }else{
                            raceSockets.remove(s);
                            drop(s);
                        }
                    }catch(Exception ex){
                        lastErr.set(ex);
                        if(isFatalHandshakeError(ex)){
                            fatal.compareAndSet(null,ex);
                            done.countDown();
                        }
                    }finally{
                        if(remaining.decrementAndGet()==0)done.countDown();
                    }
                }));
            }
            try{done.await(6800,TimeUnit.MILLISECONDS);}
            finally{
                for(Future<?> f:futures)f.cancel(true);
                Socket w=winner.get();
                for(Socket rs:raceSockets)if(rs!=w)drop(rs);
                raceSockets.clear();
            }
            Socket w=winner.get();
            if(w!=null)return w;
            if(fatal.get()!=null)throw fatal.get();
            lastErrFinal=lastErr.get();
        }
        throw lastErrFinal!=null?lastErrFinal:new SocketTimeoutException("Proxy handshake failed");
    }
    private static byte[] pinBytesFor(JSONObject proxy){
        try{
            if(proxy.has("pin")){
                byte[] b=Base64.getUrlDecoder().decode(proxy.getString("pin"));
                if(b.length==32)return b;
            }
            if(proxy.has("cert")){
                byte[] der=Base64.getUrlDecoder().decode(proxy.getString("cert"));
                return MessageDigest.getInstance("SHA-256").digest(der);
            }
        }catch(Exception ignored){}
        return null;
    }
    private synchronized NativeCore coreFor(JSONObject p)throws Exception{
        if(server.isClosed()||proxy!=p)throw new IOException("Proxy changed");
        if(executable==null||!executable.isFile()||!isPinned(p))return null;
        if(core==null||!core.alive()){
            if(core!=null)core.close();
            byte[] pin=pinBytesFor(p);
            if(pin==null)throw new IOException("Invalid pin");
            core=new NativeCore(executable,p,pin);
        }
        return core;
    }
    private Socket openCore(NativeCore active,boolean checking,int timeout)throws Exception{
        int port=active.awaitPort();
        Socket s=openRaw(LOCAL,port,1500,timeout,checking,null);
        synchronized(this){
            if(active!=core||!active.alive()||server.isClosed()||(checking&&checkAborted)){
                drop(s);
                throw new IOException("Proxy changed");
            }
        }
        return s;
    }
    private Socket connectCore(NativeCore active,String target,int port,int timeout,boolean checking)throws Exception{
        Socket s=openCore(active,checking,Math.max(timeout,16000));
        try{
            String hp=(target.contains(":")?"["+target+"]":target)+":"+port;
            send(s.getOutputStream(),"CONNECT "+hp+" HTTP/1.1\r\nHost: "+hp+
                "\r\nProxy-Authorization: Bearer "+active.token+"\r\n\r\n");
            InputStream in=s.getInputStream();
            if(!line(in).matches("HTTP/1\\.[01] 200 .*"))throw new IOException("Core CONNECT failed");
            headers(in);
            s.setSoTimeout(timeout);
            return s;
        }catch(Exception failure){
            drop(s);
            throw failure;
        }
    }
    private CheckResult checkCore(NativeCore active,String host,int timeout)throws Exception{
        Socket s=openCore(active,true,timeout);
        try{
            InputStream in=new BufferedInputStream(s.getInputStream(),8192);
            long start=System.nanoTime();
            send(s.getOutputStream(),"GET http://"+host+"/ HTTP/1.1\r\nHost: "+host+
                "\r\nProxy-Authorization: Bearer "+active.token+"\r\nConnection: close\r\n\r\n");
            String status=line(in);
            long ms=Math.max(1L,(System.nanoTime()-start)/1_000_000L);
            if(!status.matches("HTTP/1\\.[01] 200 .*"))throw new CheckTargetException();
            return new CheckResult(readIpBody(in),ms);
        }catch(IOException failure){
            if(checkAborted||!active.alive())throw failure;
            throw new CheckTargetException(failure);
        }finally{drop(s);}
    }
    private MuxClient dialOneMuxLane(JSONObject proxy,String host,int remote,boolean isCheck)throws Exception{
        Socket tls=null;
        boolean pinned=isPinned(proxy);
        if(tierLocked){
            int pref=preferredTier;
            if(pref>=0&&pref<SplitTlsSocket.MODE_COUNT&&SplitTlsSocket.isModeApplicable(pref,pinned,host)){
                try{tls=dialHedgedTls(proxy,host,remote,pref,isCheck);}
                catch(Exception ex){
                    if(isFatalHandshakeError(ex))throw ex;
                    tierLocked=false;
                }
            }
        }
        if(tls==null){
            tls=dialDiscoveryTls(proxy,host,remote,isCheck);
        }
        String hostHdr=(tls instanceof SplitTlsSocket)?((SplitTlsSocket)tls).coverSni():null;
        if(hostHdr==null||hostHdr.isEmpty())hostHdr=host;
        String username=proxy.optString("username"),password=proxy.optString("password");
        String authHdr=username.isEmpty()?"":"Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8));
        MuxClient mc;
        try{
            mc=new MuxClient(tls,hostHdr,authHdr);
        }catch(MuxClient.UnsupportedMuxException unsup){
            drop(tls);
            muxUnsupported=true;
            return null;
        }catch(Exception ex){
            drop(tls);
            throw ex;
        }
        checkSockets.remove(tls);
        if(this.proxy!=proxy||server.isClosed()){
            mc.close();
            throw new IOException("Proxy closed");
        }
        return mc;
    }
    private MuxClient getMuxClient(JSONObject proxy,String host,int remote,boolean isCheck)throws Exception{
        if(muxUnsupported)return null;
        CountDownLatch myLatch=null;
        CountDownLatch waitLatch=null;
        synchronized(muxLock){
            MuxClient best=pickBestMuxLaneLocked();
            if(best!=null){
                int live=muxLanes.size();
                long sc=best.loadScore();
                if(live<MUX_POOL_SIZE&&(live<2||sc>0))scheduleMuxLaneWarm(proxy,host,remote);
                return best;
            }
            if(muxDialLatch!=null){
                waitLatch=muxDialLatch;
            }else{
                myLatch=new CountDownLatch(1);
                muxDialLatch=myLatch;
            }
        }
        if(waitLatch!=null){
            try{waitLatch.await(15,TimeUnit.SECONDS);}
            catch(InterruptedException ie){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            synchronized(muxLock){
                MuxClient best=pickBestMuxLaneLocked();
                if(best!=null)return best;
            }
            if(muxUnsupported)return null;
            throw new SocketTimeoutException("Proxy handshake failed");
        }
        try{
            MuxClient mc=dialOneMuxLane(proxy,host,remote,isCheck);
            if(mc==null)return null;
            synchronized(muxLock){
                pickBestMuxLaneLocked();
                muxLanes.add(mc);
            }
            scheduleMuxLaneWarm(proxy,host,remote);
            return mc;
        }finally{
            synchronized(muxLock){
                if(muxDialLatch==myLatch)muxDialLatch=null;
            }
            myLatch.countDown();
        }
    }
    private Socket connect(String target,int port)throws Exception{
        return connect(target,port,7000,9000,false);
    }
    private Socket connect(String target,int port,int connectMs,int readMs,boolean isCheck)throws Exception{
        JSONObject proxy=this.proxy;
        String route=isCheck?"proxy":routes.choose(target);
        if("block".equals(route))throw new IOException();
        boolean direct="direct".equals(route);
        String host=direct?target:proxy.getString("server");
        int remote=direct?port:proxy.getInt("server_port");
        if(direct)return openRaw(host,remote,connectMs,readMs,isCheck,null);
        String scheme=proxy.getString("scheme");
        if(!"https".equals(scheme)){
            return connectOnce(proxy,scheme,host,remote,target,port,connectMs,readMs,-1,isCheck,null);
        }
        NativeCore active=coreFor(proxy);
        if(active!=null)return connectCore(active,target,port,readMs,isCheck);
        // Legacy Java client for builds without the native library.
        if(!muxUnsupported){
            String hp=(target.contains(":")?"["+target+"]":target)+":"+port;
            for(int attempt=0;attempt<2;attempt++){
                MuxClient mc=getMuxClient(proxy,host,remote,isCheck);
                if(mc==null)break;
                try{
                    long rttStart=isCheck?System.nanoTime():0L;
                    Socket st=mc.openStream(hp,Math.min(Math.max(readMs,8000),15000));
                    if(isCheck)lastRttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
                    sockets.add(st);
                    return st;
                }catch(Exception ex){
                    if(isFatalHandshakeError(ex))throw ex;
                    if(!mc.isAlive()){
                        synchronized(muxLock){muxLanes.remove(mc);}
                        if(attempt==0)continue;
                    }
                    throw ex;
                }
            }
        }
        // 1. Instant warm TLS pool hit (0ms TLS handshake)
        if(!isCheck){
            for(int tries=0;tries<2;tries++){
                Socket pooled=popWarmTls();
                if(pooled==null)break;
                scheduleWarmRefill(proxy,host,remote);
                try{return sendHttpsConnect(pooled,proxy,target,port,5000,false);}
                catch(Exception ex){
                    drop(pooled);
                    if(isFatalHandshakeError(ex))throw ex;
                }
            }
        }
        boolean pinned=isPinned(proxy);
        // 2. Hedged fast path when a working carrier tier is locked
        if(tierLocked){
            int pref=preferredTier;
            if(pref>=0&&pref<SplitTlsSocket.MODE_COUNT&&SplitTlsSocket.isModeApplicable(pref,pinned,host)){
                try{
                    Socket s=dialHedgedTls(proxy,host,remote,pref,isCheck);
                    scheduleWarmRefill(proxy,host,remote);
                    try{return sendHttpsConnect(s,proxy,target,port,Math.min(readMs,5500),isCheck);}
                    catch(Exception cex){drop(s);throw cex;}
                }catch(Exception ex){
                    if(isFatalHandshakeError(ex))throw ex;
                    tierLocked=false;
                }
            }
        }
        // 3. Singleflight 2-round discovery race
        CountDownLatch myRace;
        synchronized(raceGate){
            if(tierLocked){
                int pref=preferredTier;
                if(pref>=0&&pref<SplitTlsSocket.MODE_COUNT&&SplitTlsSocket.isModeApplicable(pref,pinned,host)){
                    Socket s=dialHedgedTls(proxy,host,remote,pref,isCheck);
                    scheduleWarmRefill(proxy,host,remote);
                    try{return sendHttpsConnect(s,proxy,target,port,Math.min(readMs,5500),isCheck);}
                    catch(Exception cex){drop(s);throw cex;}
                }
            }
            if(activeRace!=null){
                CountDownLatch waitLatch=activeRace;
                myRace=null;
                try{waitLatch.await(15,TimeUnit.SECONDS);}catch(InterruptedException ie){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            }else{
                myRace=new CountDownLatch(1);
                activeRace=myRace;
            }
        }
        if(myRace==null){
            if(tierLocked){
                Socket pooled=popWarmTls();
                if(pooled!=null){
                    scheduleWarmRefill(proxy,host,remote);
                    try{return sendHttpsConnect(pooled,proxy,target,port,5000,isCheck);}
                    catch(Exception ex){drop(pooled);if(isFatalHandshakeError(ex))throw ex;}
                }
                int pref=preferredTier;
                if(pref>=0&&pref<SplitTlsSocket.MODE_COUNT&&SplitTlsSocket.isModeApplicable(pref,pinned,host)){
                    Socket s=dialHedgedTls(proxy,host,remote,pref,isCheck);
                    scheduleWarmRefill(proxy,host,remote);
                    try{return sendHttpsConnect(s,proxy,target,port,Math.min(readMs,5500),isCheck);}
                    catch(Exception cex){drop(s);throw cex;}
                }
            }
            throw new SocketTimeoutException("Proxy handshake failed");
        }
        try{
            Socket w=dialDiscoveryTls(proxy,host,remote,isCheck);
            scheduleWarmRefill(proxy,host,remote);
            try{return sendHttpsConnect(w,proxy,target,port,Math.min(readMs,5500),isCheck);}
            catch(Exception cex){drop(w);throw cex;}
        }finally{
            synchronized(raceGate){
                if(activeRace==myRace)activeRace=null;
            }
            myRace.countDown();
        }
    }
    private Socket connectOnce(JSONObject proxy,String scheme,String host,int remote,
            String target,int port,int connectMs,int readMs,int tlsTier,boolean isCheck,Set<Socket> raceTrack)throws Exception{
        Socket s=openRaw(host,remote,connectMs,readMs,isCheck,raceTrack);
        try{
            if("https".equals(scheme)){
                Socket ssl=new SplitTlsSocket(s,tlsContext(proxy),host,remote,isPinned(proxy),tlsTier,readMs);
                sockets.remove(s);checkSockets.remove(s);
                if(raceTrack!=null)raceTrack.remove(s);
                s=ssl;
                sockets.add(s);
                if(isCheck)checkSockets.add(s);
                if(raceTrack!=null)raceTrack.add(s);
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
            drop(s);
            throw ex;
        }
    }
    private static final class CheckTargetException extends IOException {
        CheckTargetException(Throwable cause){super(cause);}
        CheckTargetException(){}
    }
    CheckResult check()throws Exception{
        checkAborted=false;
        try{return checkHost("api.ipify.org");}
        catch(CheckTargetException e){
            if(checkAborted)throw e;
            return checkHost("checkip.amazonaws.com");
        }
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
    private CheckResult checkHttpsSingleTier(JSONObject p,String server,int remote,String host,int tier,int extraDelayMs)throws Exception{
        String username=p.optString("username"),password=p.optString("password");
        Socket s=openRaw(server,remote,3500,3600+extraDelayMs,true,null);
        try{
            Socket ssl=new SplitTlsSocket(s,tlsContext(p),server,remote,isPinned(p),tier,3600+extraDelayMs,extraDelayMs);
            sockets.remove(s);checkSockets.remove(s);
            s=ssl;
            sockets.add(s);checkSockets.add(s);
            String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
            OutputStream out=s.getOutputStream();
            InputStream in=new BufferedInputStream(s.getInputStream(),8192);
            long rttStart=System.nanoTime();
            send(out,"GET http://"+host+"/ HTTP/1.1\r\nHost: "+host+"\r\n"+auth+"Connection: close\r\n\r\n");
            String status=line(in);
            long rttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
            if(status.contains(" 407 "))throw new ProtocolException("407");
            if(status.matches("HTTP/1\\.[01] 200.*")){
                return new CheckResult(readIpBody(in),rttMs);
            }
            if(!status.matches("HTTP/1\\.[01] (400|404|405|501).*"))throw new CheckTargetException();
            return null;
        }finally{
            drop(s);
        }
    }
    private CheckResult checkHost(String host)throws Exception{
        JSONObject p=this.proxy;
        String scheme=p.getString("scheme");
        String server=p.getString("server");
        int remote=p.getInt("server_port");
        if("https".equals(scheme)){
            NativeCore active=coreFor(p);
            if(active!=null)return checkCore(active,host,9000);
            // Legacy Java client for builds without the native library.
            if(!muxUnsupported){
                MuxClient mc=getMuxClient(p,server,remote,true);
                if(mc!=null){
                    long rttStart=System.nanoTime();
                    try(Socket plain=mc.openStream(host+":80",8000)){
                        plain.setSoTimeout(7000);
                        OutputStream out=plain.getOutputStream();
                        InputStream in=new BufferedInputStream(plain.getInputStream(),8192);
                        send(out,"GET / HTTP/1.0\r\nHost: "+host+"\r\nConnection: close\r\n\r\n");
                        String status=line(in);
                        long rttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
                        if(status.contains(" 407 "))throw new ProtocolException("407");
                        if(!status.matches("HTTP/1\\.[01] 200.*"))throw new CheckTargetException();
                        return new CheckResult(readIpBody(in),rttMs);
                    }catch(CheckTargetException cte){
                        throw cte;
                    }catch(Exception ex){
                        if(isFatalHandshakeError(ex))throw ex;
                        if(!mc.isAlive()){
                            synchronized(muxLock){muxLanes.remove(mc);}
                        }
                        throw ex;
                    }finally{
                        for(Socket s:checkSockets)drop(s);
                        checkSockets.clear();
                    }
                }
            }
            // Fallback for older servers without /ws: 2-round staggered LTE-safe carrier race.
            int[] tiers=tierOrder(isPinned(p),server);
            Exception lastErrFinal=null;
            boolean useFallbackConnect=false;
            for(int round=0;round<2;round++){
                if(checkAborted)throw new IOException("aborted");
                final int extra=round*45;
                CountDownLatch done=new CountDownLatch(1);
                AtomicReference<CheckResult> winner=new AtomicReference<>();
                AtomicReference<Exception> fatal=new AtomicReference<>();
                AtomicReference<Exception> lastErr=new AtomicReference<>();
                AtomicBoolean fallbackConnect=new AtomicBoolean(false);
                AtomicInteger remaining=new AtomicInteger(tiers.length);
                List<Future<?>> futures=new ArrayList<>(tiers.length);
                for(int i=0;i<tiers.length;i++){
                    final int idx=i;
                    final int tier=tiers[i];
                    futures.add(pool.submit(()->{
                        try{
                            if(idx>0){
                                if(done.await(idx*280L,TimeUnit.MILLISECONDS))return;
                            }
                            if(done.getCount()==0||checkAborted)return;
                            CheckResult res=checkHttpsSingleTier(p,server,remote,host,tier,extra);
                            if(res!=null){
                                if(winner.compareAndSet(null,res)){
                                    preferredTier=tier;
                                    tierLocked=true;
                                    done.countDown();
                                }
                            }else{
                                preferredTier=tier;
                                tierLocked=true;
                                fallbackConnect.set(true);
                                done.countDown();
                            }
                        }catch(Exception ex){
                            lastErr.set(ex);
                            if(isFatalHandshakeError(ex)){
                                fatal.compareAndSet(null,ex);
                                done.countDown();
                            }
                        }finally{
                            if(remaining.decrementAndGet()==0)done.countDown();
                        }
                    }));
                }
                try{
                    done.await(7200,TimeUnit.MILLISECONDS);
                }finally{
                    for(Future<?> f:futures)f.cancel(true);
                    for(Socket s:checkSockets)drop(s);
                    checkSockets.clear();
                }
                if(winner.get()!=null){
                    scheduleWarmRefill(p,server,remote);
                    return winner.get();
                }
                if(fatal.get()!=null)throw fatal.get();
                if(fallbackConnect.get()){
                    useFallbackConnect=true;
                    break;
                }
                lastErrFinal=lastErr.get();
            }
            if(!useFallbackConnect){
                throw lastErrFinal!=null?lastErrFinal:new SocketTimeoutException("Server timed out");
            }
        }else if("http".equals(scheme)){
            String username=p.optString("username"),password=p.optString("password");
            Socket s=openRaw(server,remote,6000,7000,true,null);
            try{
                String auth=username.isEmpty()?"":"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString((username+":"+password).getBytes(StandardCharsets.UTF_8))+"\r\n";
                OutputStream out=s.getOutputStream();
                InputStream in=new BufferedInputStream(s.getInputStream(),8192);
                long rttStart=System.nanoTime();
                send(out,"GET http://"+host+"/ HTTP/1.1\r\nHost: "+host+"\r\n"+auth+"Connection: close\r\n\r\n");
                String status=line(in);
                long rttMs=Math.max(1L,(System.nanoTime()-rttStart)/1_000_000L);
                if(status.contains(" 407 "))throw new ProtocolException("407");
                if(status.matches("HTTP/1\\.[01] 200.*")){
                    return new CheckResult(readIpBody(in),rttMs);
                }
                if(!status.matches("HTTP/1\\.[01] (400|404|405|501).*"))throw new CheckTargetException();
            }finally{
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
            for(Socket s:checkSockets)drop(s);
            checkSockets.clear();
        }
    }
}
