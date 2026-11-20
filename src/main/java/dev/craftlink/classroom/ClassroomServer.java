package dev.craftlink.classroom;

import com.google.gson.*;
import dev.craftlink.network.NetworkAddresses;
import dev.craftlink.network.ExternalEndpoint;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.timeout.IdleStateHandler;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;

/** Separate endpoint: classroom participants can never control the teacher's player. */
public final class ClassroomServer {
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor(r -> { var t = new Thread(r,"CraftLink classroom"); t.setDaemon(true); return t; });
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private EventLoopGroup boss, workers;
    private Channel listener;
    private volatile ClassroomRoom room;
    private volatile String status = "停止中", url = "";
    private List<String> hosts = List.of(); private int hostIndex, port;
    private String externalUrl = "";
    public ClassroomRoom room() { return room; }
    public boolean running() { return room != null; }
    public String status() { return status; }
    public String url() { return url; }
    public void start(int requestedPort, String bind, String advertised) { start(requestedPort, bind, advertised, ""); }
    public void start(int requestedPort, String bind, String advertised, String external) {
        if(!dev.craftlink.network.ConnectionPolicy.remoteEnabled() && !external.isEmpty()){status="この配布版はローカル接続専用です";return;}
        String normalized = ExternalEndpoint.normalize(external);
        lifecycle.execute(() -> startInternal(requestedPort, normalized.isEmpty() ? bind : "127.0.0.1", advertised, normalized));
    }
    private synchronized void startInternal(int requestedPort, String bind, String advertised, String external) {
        if (room != null) return;
        status = "起動中";
        ClassroomRoom next = new ClassroomRoom();
        try {
            externalUrl = external;
            hosts = bind.equals("127.0.0.1") && advertised.isEmpty() ? List.of("127.0.0.1") : NetworkAddresses.discover(advertised);
            boss = new NioEventLoopGroup(1); workers = new NioEventLoopGroup(2);
            listener = new ServerBootstrap().group(boss, workers).channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true).childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override protected void initChannel(SocketChannel channel) { channel.pipeline().addLast(new IdleStateHandler(5,0,0),new HttpServerCodec(),new HttpObjectAggregator(8192),new Handler(next, external)); }
                }).bind(bind, requestedPort).sync().channel();
            port = ((InetSocketAddress)listener.localAddress()).getPort(); hostIndex = 0;
            updateUrl(next); status = "参加受付中";
            // Publish readiness only after the connection URL and listener are ready.
            room = next;
        } catch (Exception failure) { stopInternal(); status = "起動失敗: " + failure.getClass().getSimpleName(); }
    }
    public synchronized void nextAddress() { if (room != null && !hosts.isEmpty()) { hostIndex = (hostIndex + 1) % hosts.size(); updateUrl(room); } }
    private void updateUrl(ClassroomRoom current) { url = (externalUrl.isEmpty() ? "http://" + hosts.get(hostIndex) + ":" + port : externalUrl) + "/classroom.html#" + current.token(); }
    public void stop() { lifecycle.execute(this::stopInternal); }
    private synchronized void stopInternal() {
        ClassroomRoom old = room; room = null; if (old != null) old.close();
        if (listener != null) { listener.close(); listener = null; }
        if (boss != null) { boss.shutdownGracefully(0,2,TimeUnit.SECONDS); boss = null; }
        if (workers != null) { workers.shutdownGracefully(0,2,TimeUnit.SECONDS); workers = null; }
        hosts = List.of(); url = externalUrl = ""; status = "停止中";
    }
    public void shutdown() { if (closed.compareAndSet(false,true)) { stop(); lifecycle.shutdown(); } }
    private static final class PeerSocket implements ClassroomRoom.Socket {
        private final Channel channel;
        PeerSocket(Channel channel) { this.channel = channel; }
        public void send(String json) {
            if (!channel.isWritable()) { channel.close(); return; }
            channel.writeAndFlush(new TextWebSocketFrame(json));
        }
        public boolean sendVideo(byte[] packet) {
            if (!channel.isActive() || !channel.isWritable()) return false;
            channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(packet))); return true;
        }
        public void close() { channel.close(); }
    }
    private static final class Handler extends SimpleChannelInboundHandler<Object> {
        private final ClassroomRoom room;
        private final String external;
        private UUID peer;
        private PeerSocket socket;
        private boolean upgraded;
        private long window = System.nanoTime(); private int messages;
        Handler(ClassroomRoom room, String external) { this.room = room; this.external = external; }
        @Override protected void channelRead0(ChannelHandlerContext ctx, Object message) throws Exception {
            if (message instanceof FullHttpRequest request) { http(ctx,request); return; }
            if (message instanceof CloseWebSocketFrame) { ctx.close(); return; }
            if (!upgraded || !(message instanceof TextWebSocketFrame frame) || room.expired()) { ctx.close(); return; }
            if (System.nanoTime() - window >= 1_000_000_000L) { window = System.nanoTime(); messages = 0; }
            if (++messages > 60) { ctx.close(); return; }
            JsonObject data = JsonParser.parseString(frame.text()).getAsJsonObject();
            String type = data.get("type").getAsString();
            if(frame.content().readableBytes()>2048&&!type.equals("skinUpload")){ctx.close();return;}
            if (peer == null) {
                if (!type.equals("hello")) { ctx.close(); return; }
                socket = new PeerSocket(ctx.channel());
                peer = room.join(data.get("token").getAsString(), data.has("resume") ? data.get("resume").getAsString() : "", socket,data.has("name")?data.get("name").getAsString():null,data.has("skin")?data.get("skin").getAsString():null); return;
            }
            switch (type) {
                case "ui" -> room.ui(peer,socket,new ClassroomRoom.UiAction(data.get("action").getAsString(),data.has("menu")?data.get("menu").getAsInt():-1,data.has("slot")?data.get("slot").getAsInt():-1,data.has("button")?data.get("button").getAsInt():0,data.has("text")?data.get("text").getAsString():""));
                case "skinUpload" -> room.uploadSkin(peer,socket,data.get("image").getAsString(),data.has("slim")&&data.get("slim").getAsBoolean());
                case "profile" -> room.profile(peer,socket,data.get("name").getAsString(),data.get("skin").getAsString());
                case "ping" -> {
                    var pong = new JsonObject(); pong.addProperty("type", "pong"); pong.addProperty("videoStatus", room.videoStatus()); socket.send(pong.toString());
                }
                case "disconnect" -> { room.remove(peer); ctx.close(); }
                case "video" -> room.video(peer, socket, data.get("enabled").getAsBoolean(), data.has("quality") ? dev.craftlink.video.BotVideoQuality.parse(data.get("quality").getAsString()) : dev.craftlink.video.BotVideoQuality.BALANCED);
                case "frameAck" -> room.frameAck(peer, socket, data.get("frame").getAsInt());
                case "creative" -> room.creative(peer,socket,data.has("tab")?data.get("tab").getAsString():"",data.has("page")?data.get("page").getAsInt():0,data.has("item")?data.get("item").getAsInt():-1);
                case "moveItem" -> room.moveItem(peer,socket,data.get("source").getAsInt(),data.get("target").getAsInt(),data.has("half")&&data.get("half").getAsBoolean(),data.has("count")?data.get("count").getAsInt():-1);
                case "equip" -> room.equip(peer,socket,data.get("slot").getAsInt(),data.get("target").getAsInt());
                case "inventory" -> room.inventory(peer,socket,data.has("slot") ? data.get("slot").getAsInt() : -1);
                case "drop" -> room.drop(peer,socket,data.has("slot")?data.get("slot").getAsInt():-1,data.has("all")&&data.get("all").getAsBoolean(),data.has("count")?data.get("count").getAsInt():-1);
                case "flight" -> room.flight(peer,socket);
                case "preferences" -> room.preferences(peer,socket,data.has("autoJump")&&data.get("autoJump").getAsBoolean());
                case "input" -> {
                    JsonArray buttons = data.getAsJsonArray("held"); if (buttons.size() > ClassroomRoom.BUTTONS.size()) throw new IllegalArgumentException();
                    Set<String> held = new HashSet<>(); for (JsonElement button : buttons) held.add(button.getAsString());
                    var target=data.has("target")&&!data.get("target").isJsonNull()?data.getAsJsonObject("target"):null;
                    room.input(peer, socket, held, data.get("dx").getAsDouble(), data.has("dy") ? data.get("dy").getAsDouble() : 0,target==null?null:new ClassroomRoom.Touch(target.get("frame").getAsInt(),target.get("x").getAsDouble(),target.get("y").getAsDouble()),data.has("moveX")&&data.has("moveZ")?new ClassroomRoom.Move(data.get("moveX").getAsDouble(),data.get("moveZ").getAsDouble()):null);
                }
                default -> throw new IllegalArgumentException("Unsupported classroom message");
            }
        }
        private void http(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
            if(!dev.craftlink.network.ConnectionPolicy.allows(ctx.channel().remoteAddress())){ctx.close();return;}
            if (!request.decoderResult().isSuccess() || request.method() != HttpMethod.GET) { ctx.close(); return; }
            String path = new QueryStringDecoder(request.uri()).path();
            if (path.equals("/classroom/ws")) {
                String host = request.headers().get(HttpHeaderNames.HOST), origin = request.headers().get(HttpHeaderNames.ORIGIN);
                if (!ExternalEndpoint.allowed(ctx.channel().remoteAddress(),host,origin,external) || room.expired()) { ctx.close(); return; }
                var handshaker = new WebSocketServerHandshakerFactory((external.isEmpty() ? "ws://"+host : external.replaceFirst("^https:","wss:"))+path,null,false,98304).newHandshaker(request);
                if (handshaker == null) { ctx.close(); return; }
                handshaker.handshake(ctx.channel(),request); upgraded = true; return;
            }
            if (!path.matches("/[a-zA-Z0-9_./-]*") || path.contains("..")) { ctx.close(); return; }
            String resource = path.equals("/") ? "/web/classroom.html" : "/web"+path;
            byte[] bytes; try (var stream = ClassroomServer.class.getResourceAsStream(resource)) { bytes = stream == null ? null : stream.readAllBytes(); }
            var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,bytes == null ? HttpResponseStatus.NOT_FOUND : HttpResponseStatus.OK,Unpooled.wrappedBuffer(bytes == null ? new byte[0] : bytes));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE,path.endsWith(".js") ? "text/javascript" : path.endsWith(".css") ? "text/css" : "text/html; charset=utf-8")
                .set(HttpHeaderNames.CONTENT_LENGTH,response.content().readableBytes()).set("Cache-Control","no-store").set("Referrer-Policy","no-referrer").set("X-Content-Type-Options","nosniff")
                .set("Content-Security-Policy","default-src 'self'; connect-src 'self' ws: wss:; style-src 'self'; img-src 'self' blob: data:; frame-ancestors 'none'");
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
        @Override public void channelInactive(ChannelHandlerContext ctx) { if (peer != null) room.disconnect(peer,socket); }
        @Override public void userEventTriggered(ChannelHandlerContext ctx,Object event) { ctx.close(); }
        @Override public void exceptionCaught(ChannelHandlerContext ctx,Throwable failure) { ctx.close(); }
    }
}
