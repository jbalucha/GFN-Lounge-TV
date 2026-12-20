package br.tv.prisma.cloud

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.*
import android.view.KeyEvent.*
import android.view.MotionEvent.*
import android.util.Base64
import app.kumori.tv.data.*
import app.kumori.tv.stream.*
import kotlinx.coroutines.*
import org.webrtc.SurfaceViewRenderer
import org.json.JSONObject
import kotlin.math.*

class Player(val a:Main):StreamEngine.Listener{
    val cm=Cloudmatch{a.token()}
    var cloud:CloudSession?=null
    private var resuming=false
    private var gameId=""
    val queueVideo=QueueVideo(a)
    private var confirm:android.app.AlertDialog?=null
    private var waiting=true
    private fun confirmExit(){
        if(!waiting){if(!active)close();return}
        if(confirm!=null)return
        val dialog=android.app.AlertDialog.Builder(a)
            .setTitle(if(resuming)a.tr("Cancelar retomada?","Cancel resume?") else a.tr("Sair da fila?","Leave the queue?"))
            .setMessage(if(resuming)a.tr("O app vai se desconectar sem fechar a sessão.","The app will disconnect without ending the session.") else a.tr("Você perderá sua posição.","You will lose your place."))
            .setNegativeButton(a.tr("Continuar esperando","Keep waiting"),null)
            .setPositiveButton(if(resuming)a.tr("Desconectar","Disconnect") else a.tr("Sair da fila","Leave queue")){_,_->close()}
            .setOnDismissListener{confirm=null}.create()
        confirm=dialog
        dialog.show()
        dialog.getButton(-2).requestFocus()
    }
    var engine:StreamEngine?=null
    val cfg=a.conf
    val web=cfg.optString("engine")=="web"
    val mode=cfg.optInt("decoder",0)
    var stats=cfg.optBoolean("stats")
    val enc=InputEncoder()
    var socket:Signaling?=null
    var view:View?=null
    var surface:Surface?=null
    var mainJob:Job?=null
    var timer:Job?=null
    var padJob:Job?=null
    var active=false
    var menu=false
    var mouse=false
    var closed=false
    lateinit var config:StreamEngine.Config
    /** One controller's state. Each physical gamepad gets its own slot, 0 to 3. */
    class Pad{var buttons=0;var hat=0;val axes=IntArray(6);var changed=false}
    val pads=arrayOfNulls<Pad>(4)
    /** Input device id -> its slot. The remote and keyboards have none: they share slot 0. */
    val slotOf=HashMap<Int,Int>()
    /** The slots in use as NVIDIA reads them: bit i for slot i, bit i+8 marks it as an XInput pad. */
    var connected=0
    var dx=0f
    var dy=0f
    var currentRegion=""
    var tries=0
    var allocatedMode=""
    var failure:JSONObject?=null
    fun ui(block:()->Unit){a.runOnUiThread{if(!closed && a.player===this)block()}}
    fun begin(id:String,title:String,owned:Boolean,age:Int?,resume:Boolean){
        resuming=resume
        gameId=id
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainJob=a.scope.launch{
            try{
                val h=cfg.optInt("height",1080)
                val w=h*16/9
                val fps=cfg.optInt("fps",60)
                val max=cfg.optInt("rate",35)*1000
                val codec=cfg.optString("codec","AUTO")
                val r=LaunchRequest(id,w,h,fps,8,!web && mode!=0,Nvidia.locale,"en-US",title,owned,
                    route=if(h>=2160)Route.TV else Route.WEB,codec=codec,maxKbps=max,userAge=age)
                a.ending?.takeIf{it.isActive}?.let{previous->
                    a.emit("finishing")
                    if(withTimeoutOrNull(15000){previous.join();true}!=true)error(a.tr("A sessão anterior ainda está sendo encerrada.","The previous session is still ending."))
                }
                val directory=a.getDirectory()
                if(resume)a.emit("resuming")
                val available=try{
                    cm.discover(a.sessionBases(directory),setOf(id)).firstOrNull()
                }catch(c:CancellationException){throw c}
                catch(e:Exception){if(resume)throw e else null}
                val result=if(resume){
                    val match=available?:throw SessionException("Expired",49)
                    val target=directory.regions.find{it.url.trimEnd('/')==match.streamingBase}
                    val requested=r.copy(route=if(match.streamingBase.contains(".geforcenow.nvidiagrid.net"))Route.DESKTOP else r.route)
                    val previous=cm.claim(match,requested)
                    currentRegion=target?.name?:a.provider!!.name
                    allocatedMode="${previous.height?:h}p · ${previous.fps?:fps} FPS"
                    a.emit("attempt",obj("number" to 1,"region" to currentRegion,"mode" to allocatedMode,"resume" to true))
                    Allocation(Attempt(target?:Nvidia.Region(currentRegion,match.streamingBase),requested),previous)
                }else{
                    if(available!=null){
                        close(a.tr("Partida encontrada. Selecione Retomar sessão.","Game found. Select Resume session."))
                        return@launch
                    }
                    val plan=SessionStart.attempts(directory,a.selection,r)
                    SessionStart.allocate(plan,progress={i,attempt->
                    val x=attempt.request
                    currentRegion=attempt.server.name.ifBlank{a.provider!!.name}
                    allocatedMode="${x.height}p · ${x.fps} FPS"
                    tries=i+1
                    a.emit("attempt",obj("number" to tries,"region" to currentRegion,"mode" to allocatedMode))
                },create={attempt->cm.create(attempt.server.url,attempt.request,onCheck={ui{a.emit("checkingSession")}})})
                }
                val accepted=result.attempt.request
                var s=result.session
                cloud=s
                val clock=QueueClock()
                val joined=SystemClock.elapsedRealtime()
                var failures=0
                var missingAddress=0
                var adPendingSince=0L
                var lastReply=joined
                var pendingUpdate:AdEvent?=null
                while(true){
                    ensureActive()
                    val now=SystemClock.elapsedRealtime()
                    if(s.status==7){
                        cloud=null
                        failure=obj("region" to currentRegion,"expired" to true,"state" to 7,"mode" to allocatedMode)
                        close()
                        return@launch
                    }
                    if(s.ready && !s.signalingUrl.isNullOrBlank() && !s.paused && !s.adsRequired)break
                    if(s.ready && !s.paused && !s.adsRequired){
                        check(++missingAddress<=10){a.tr("O servidor não informou o endereço do vídeo.","No video address received.")}
                        a.emit("waitingVideo")
                    }else{
                        check(s.status==1 || s.ready){a.tr("O serviço interrompeu a espera.","The service interrupted the wait.")}
                        if(!queueVideo.failed)queueVideo.sync(s)
                        val paused=s.paused || s.adsRequired || queueVideo.showing
                        if(paused && !queueVideo.showing){
                            if(adPendingSince==0L)adPendingSince=now
                            check(now-adPendingSince<45000L){a.tr("A fila está pausada. O provedor não liberou o vídeo necessário.","The queue is paused. The required video is unavailable.")}
                        }else adPendingSince=0
                        val eta=clock.estimate((now-joined)/1000,s.queuePosition,s.estimateSeconds,paused)
                        a.emit("queue",obj("position" to s.queuePosition,"elapsed" to (now-joined)/1000,
                            "remaining" to eta,"providerEta" to (s.estimateSeconds!=null),
                            "step" to s.setupStep,"paused" to paused,"ad" to queueVideo.showing,
                            "age" to (now-lastReply)/1000,"retry" to (failures>0)))
                    }
                    val delayMs=when{
                        failures>0->min(6500L,1250L*failures)
                        s.ready || (s.queuePosition?:0)<=5->1400L
                        else->2500L
                    }
                    if(pendingUpdate!=null)delay(delayMs)
                    else pendingUpdate=withTimeoutOrNull(delayMs){queueVideo.events.receive()}
                    try{
                        val update=pendingUpdate
                        val fresh=if(update!=null){
                            val answer=cm.reportAd(s,update)
                            pendingUpdate=null
                            if(update.action==5)error(a.tr("Não foi possível reproduzir o anúncio exigido para esta fila.","Could not play the required queue video."))
                            answer?:cm.poll(s)
                        }else cm.poll(s)
                        s=fresh
                        cloud=s
                        lastReply=SystemClock.elapsedRealtime()
                        failures=0
                    }catch(e:Exception){
                        ensureActive()
                        if(e is CancellationException)throw e
                        val transient=e is java.io.IOException || (e is SessionException && !e.account &&
                            e.statusCode !in listOf(49,69) && e.http !in listOf(404,410,429) &&
                            (e.retryable || e.http in listOf(408,425)))
                        if(!transient)throw e
                        if(++failures>5 || SystemClock.elapsedRealtime()-lastReply>45000L){
                            error(a.tr("A conexão com a fila não voltou a responder. Confira a rede e tente novamente.",
                                "The queue is not responding. Check your connection and try again."))
                        }
                    }
                }
                waiting=false
                confirm?.dismiss()
                queueVideo.release()
                config=StreamEngine.Config(s.width?:accepted.width,s.height?:accepted.height,s.fps?:accepted.fps,max,codec,8)
                a.emit("connecting")
                a.media.paused=true
                a.media.clear()
                if(web)openWeb(s) else openNative(s)
                timer=a.scope.launch{delay(40000);if(!active)close(a.tr("O vídeo não iniciou. Tente outro motor ou uma resolução menor.","Video timed out. Try a different engine or a lower resolution."))}
            }catch(e:CancellationException){throw e}
            catch(e:RegionUnavailable){
                failure=obj("region" to a.selection,"missing" to true)
                close()
            }catch(e:SessionException){
                if(resume && cloud==null){
                    val expired=e.statusCode==49 || e.http in listOf(404,410)
                    close(if(expired)a.tr("Esta sessão expirou. Selecione Jogar agora para começar outra.","This session expired. Select Play now to start again.")
                        else a.tr("Não foi possível retomar. Confira a sessão e tente novamente.","Could not resume. Check the session and try again."))
                }else if(cloud!=null && (e.statusCode in listOf(69,49) || e.http in listOf(404,410))){
                    cloud=null
                    failure=obj("region" to currentRegion,"expired" to true,"status" to e.statusCode,
                        "http" to e.http,"ref" to e.reference,"mode" to allocatedMode)
                    close()
                }else if(e.statusCode==4){
                    failure=obj("region" to currentRegion,"status" to 4,"http" to e.http,"ref" to e.reference,
                        "tries" to tries,"mode" to allocatedMode,"inQueue" to (cloud!=null),"issued" to e.sessionIssued,
                        "check" to e.verification,"sessionError" to e.sessionError,"state" to e.sessionStatus)
                    close()
                }else close(e.message.orEmpty())
            }catch(t:Throwable){
                close(if(resume && cloud==null)a.tr("Não foi possível consultar a sessão. Tente novamente.","Session check failed. Please retry.")
                    else t.message?:t.javaClass.simpleName)
            }
        }
    }
    fun openNative(s:CloudSession){
        VideoOutput.compatible=mode==0
        VideoOutput.texture=mode==1
        VideoOutput.stalls=0
        VideoOutput.decoderName=null
        Rtc.factory(a)
        fun start(){
            if(closed || engine!=null)return
            engine=StreamEngine(a,s,config,this).also{it.collectStats=stats;it.start()}
        }
        val v=when(mode){
            1->TextureView(a).apply{
                surfaceTextureListener=object:TextureView.SurfaceTextureListener{
                    override fun onSurfaceTextureAvailable(st:SurfaceTexture,w:Int,h:Int){
                        if(closed)return
                        st.setDefaultBufferSize(config.width,config.height)
                        surface=Surface(st)
                        VideoOutput.surface=surface
                        start()
                    }
                    override fun onSurfaceTextureDestroyed(st:SurfaceTexture):Boolean{
                        if(!closed)VideoOutput.surface=null
                        surface?.release();surface=null
                        return true
                    }
                    override fun onSurfaceTextureSizeChanged(st:SurfaceTexture,w:Int,h:Int){}
                    override fun onSurfaceTextureUpdated(st:SurfaceTexture){}
                }
            }
            2->SurfaceView(a).apply{
                holder.addCallback(object:SurfaceHolder.Callback{
                    override fun surfaceCreated(h:SurfaceHolder){if(!closed){VideoOutput.surface=h.surface;start()}}
                    override fun surfaceChanged(h:SurfaceHolder,format:Int,w:Int,height:Int){}
                    override fun surfaceDestroyed(h:SurfaceHolder){if(!closed)VideoOutput.surface=null}
                })
            }
            else->SurfaceViewRenderer(a).apply{
                init(Rtc.egl.eglBaseContext,null)
                setEnableHardwareScaler(true)
                VideoOutput.renderer=this
            }
        }
        view=v
        a.root.addView(v,0)
        if(mode==0)start()
    }
    var threshold=300
    var chosen="H264"
    fun openWeb(s:CloudSession){
        val url=s.signalingUrl?:error("Signaling unavailable")
        val ice=arr(s.ice.map{obj("urls" to arr(it.urls),"username" to it.username,"credential" to it.credential)})
        a.emit("webInit",obj("ice" to ice,"stats" to stats))
        socket=Signaling(url,s.id,"${config.width}x${config.height}",false,Signaling.newPeerName(),object:Signaling.Events{
            override fun onOpen(){}
            override fun onClosed(reason:String)=ui{if(!active)close(reason)}
            override fun onRemoteCandidate(candidate:String,sdpMid:String?,sdpMLineIndex:Int)=ui{
                a.emit("ice",obj("candidate" to candidate,"sdpMid" to sdpMid,"sdpMLineIndex" to sdpMLineIndex))
            }
            override fun onOffer(sdp:String){
                val fixed=s.serverIp?.let{Sdp.fixServerIp(sdp,it)}?:sdp
                val options=Sdp.offeredCodecs(fixed)
                threshold=Sdp.partialReliableThreshold(fixed)?:300
                ui{a.emit("offer",obj("sdp" to fixed,"wanted" to config.codec,"offered" to arr(options),"threshold" to threshold))}
            }
        }).also{it.connect()}
    }
    fun command(action:String,o:JSONObject){
        if(closed)return
        when(action){
            "stop"->if(!active)confirmExit()
            "disconnect"->if(active && menu)close(a.tr("TV desconectada. Você pode retomar enquanto a sessão estiver disponível.","Disconnected. Resume while the session is available."),terminate=false)
            "finish"->if(active && menu)close(terminate=true)
            "mode"->{
                menu=o.optBoolean("menu")
                mouse=o.optBoolean("mouse")
                reset()
            }
            "keyboard"->a.dialog(true)
            "stats"->{
                stats=o.optBoolean("value")
                engine?.collectStats=stats
                cfg.put("stats",stats)
                a.vault.prefs.edit().putString("config",cfg.toString()).apply()
            }
            "select"->if(web){
                chosen=o.getString("codec")
                val off=Sdp.keepCodec(o.getString("sdp"),chosen)
                val m=cloud?.media
                a.emit("selected",obj("offer" to off,"ip" to m?.ip,"port" to m?.port,"ufrag" to Sdp.value(off,"a=ice-ufrag:")))
            }
            "answer"->if(web){
                val sdp=o.getString("sdp")
                val c=config
                val p=Sdp.StreamParams(c.width,c.height,c.width,c.height,c.fps,c.maxKbps,Sdp.negotiatedCodec(sdp)?:chosen,8,threshold,Sdp.credentials(sdp))
                socket?.sendAnswer(sdp,Sdp.nvst(p))
            }
            "munge"->if(web)a.emit("munged",Sdp.mungeAnswer(o.getString("sdp"),config.maxKbps))
            "candidate"->if(web)socket?.sendCandidate(o.optString("candidate"),o.optString("sdpMid","0"),o.optInt("sdpMLineIndex"))
            "handshake"->if(web)enc.version=o.optInt("version",2)
            "frame"->if(web)onFirstFrame()
            "webError"->if(web)close(o.optString("reason"))
        }
    }
    override fun onFirstFrame()=ui{
        if(active)return@ui
        active=true
        a.recordGame(gameId,cloud?.regionBase.orEmpty())
        timer?.cancel()
        a.emit("playing",obj("web" to web,"stats" to stats,"region" to currentRegion))
        if(tries>1)a.message("$currentRegion  •  ${config.height}p  •  ${config.fps} FPS")
        padJob=a.scope.launch{
            var tick=0
            while(isActive){
                delay(12)
                tick++
                if(!menu){
                    if(tick%80==0)dropGonePads()
                    if(mouse){
                        val p=pads[0]?:pads.firstOrNull{it!=null}
                        if(p!=null){
                            val b=p.buttons or p.hat
                            dx+=p.axes[2]/2000f+(if(b and 8>0)10 else if(b and 4>0)-10 else 0)
                            dy+=-p.axes[3]/2000f+(if(b and 2>0)10 else if(b and 1>0)-10 else 0)
                        }
                    }else for(i in 0..3){val p=pads[i]?:continue;if(p.changed || tick%9==0)pad(i)}
                    val x=dx.toInt(); val y=dy.toInt()
                    if(x!=0 || y!=0){dx-=x;dy-=y;if(web)packet(enc.mouseMove(x,y))else engine?.sendMouseMove(x,y)}
                }
                if(web && tick%160==0)packet(enc.heartbeat())
            }
        }
    }
    override fun onStats(s:StreamStats)=ui{
        if(stats && active)a.emit("stats",obj(
            "fps" to s.fps,"rx" to s.receivedFps,"mb" to s.bitrateMbps,"ping" to s.rttMs,
            "loss" to s.packetLossPct,"w" to s.width,"h" to s.height,"codec" to s.codec,
            "decode" to s.decodeMs,"jitter" to s.jitterMs,"buffer" to s.jitterBufferMs,
            "dropped" to s.framesDropped,"decoded" to s.framesDecoded,"lost" to s.packetsLost,
            "freezes" to s.freezes,"decoder" to s.decoder,"protocol" to s.transport,
            "bandwidth" to s.availableMbps,"audioLoss" to s.audioLossPct,
            "nacks" to s.nacks,"pli" to s.keyframeRequests))
    }
    override fun onClosed(reason:String,error:Boolean)=ui{close(reason)}
    override fun onTimeWarning(code:Int,secondsLeft:Int?)=ui{a.message(a.tr("Tempo restante","Remaining time")+" · "+(secondsLeft?.let{"$it s"}?:"GFN"))}
    override fun onProgress(step:String){}
    override fun onConnected(){}
    override fun onInputReady(){}
    fun back():Boolean{
        if(!active)confirmExit() else {if(mouse){mouse=false;reset()} else {menu=!menu;reset()};a.emit("overlay",obj("menu" to menu,"mouse" to mouse))}
        return true
    }
    fun reset(){
        for(p in pads)if(p!=null){p.buttons=0;p.hat=0;p.axes.fill(0)}
        dx=0f;dy=0f
        if(active){for(i in 0..3)if(pads[i]!=null)pad(i);click(false,1);click(false,3)}
    }
    fun packet(b:ByteArray){a.js("rtcPacket('"+Base64.encodeToString(b,Base64.NO_WRAP)+"')")}
    /** Sends slot [i]'s state. [announce] sends it on the reliable channel, as a controller arriving or leaving. */
    fun pad(i:Int,announce:Boolean=false){
        val p=pads[i]?:return
        p.changed=false
        val b=p.buttons or p.hat;val x=p.axes
        if(web)packet(enc.gamepad(i,connected,b,x[0],x[1],x[2],x[3],x[4],x[5],false))
        else engine?.sendGamepad(i,connected,b,x[0],x[1],x[2],x[3],x[4],x[5],reliable=announce)
    }
    /**
     * The slot for this event. A gamepad gets the lowest free slot the first time it is used, so
     * the first controller to press something is player 1. The remote and keyboards share slot 0.
     * Returns -1 for a fifth controller: there are four slots, and it is ignored.
     */
    fun padFor(e:InputEvent):Int{
        // A real controller has both: TV remotes can claim to be a joystick, and Android's
        // virtual search device claims to be a gamepad.
        val d=e.device
        val gamepad=d!=null && !d.isVirtual && d.supportsSource(InputDevice.SOURCE_GAMEPAD) && d.supportsSource(InputDevice.SOURCE_JOYSTICK)
        if(!gamepad){addPad(0);return 0}
        slotOf[e.deviceId]?.let{return it}
        dropGonePads()
        val i=(0..3).firstOrNull{it !in slotOf.values}?:return -1
        slotOf[e.deviceId]=i
        android.util.Log.i("Kumori","controller ${d?.name} (${e.deviceId}) is player ${i+1}")
        addPad(i)
        return i
    }
    /** Puts slot [i] in the bitmap; a new controller is announced with a neutral report. */
    fun addPad(i:Int){
        if(pads[i]!=null)return
        pads[i]=Pad()
        connected=connected or (1 shl i) or (1 shl (i+8))
        if(active)pad(i,announce=true)
    }
    /**
     * A gamepad that was switched off or unplugged: release its buttons under the old bitmap,
     * then announce the bitmap without it, with a neutral report on its own slot.
     */
    fun dropGonePads(){
        for((dev,i) in slotOf.entries.toList()){
            if(InputDevice.getDevice(dev)!=null)continue
            slotOf.remove(dev)
            val p=pads[i]?:continue
            p.buttons=0;p.hat=0;p.axes.fill(0)
            pad(i,announce=true)
            pads[i]=null
            connected=connected and ((1 shl i) or (1 shl (i+8))).inv()
            if(web)packet(enc.gamepad(i,connected,0,0,0,0,0,0,0,false))
            else engine?.sendGamepad(i,connected,0,0,0,0,0,0,0,reliable=true)
        }
    }
    fun click(d:Boolean,n:Int){if(web)packet(enc.mouseButton(d,n))else engine?.sendMouseButton(d,n)}
    fun sendKey(d:Boolean,k:Keymap.Key,mods:Int=0){if(web)packet(enc.key(d,k.vk,k.scan,mods))else engine?.sendKey(d,k,mods)}
    fun type(s:String){
        if(!web)engine?.typeText(s)
        else a.scope.launch{
            for(c in s){
                if(closed)break
                val (k,shift)=Keymap.forChar(c)?:continue
                val sh=Keymap.Key(0xA0,0xE1)
                if(shift)sendKey(true,sh)
                sendKey(true,k,if(shift)1 else 0);sendKey(false,k)
                if(shift)sendKey(false,sh)
                delay(15)
            }
        }
    }
    fun key(e:KeyEvent):Boolean{
        if(!active || menu)return false
        val down=e.action==KeyEvent.ACTION_DOWN
        val k=e.keyCode
        if(k==KEYCODE_MENU||k==KEYCODE_BUTTON_MODE){if(down&&e.repeatCount==0)back();return true}
        if(mouse && k in listOf(23,66,96,97)){click(down,if(k==97)3 else 1);return true}
        val mask=when(k){
            19->1;20->2;21->4;22->8;108->16;109->32;106->64;107->128;102->256;103->512
            96,23->4096;97->8192;99->16384;100->32768;else->0
        }
        if(k==104||k==105){val i=padFor(e);if(i<0)return true;pads[i]!!.axes[k-104]=if(down)255 else 0;pad(i);return true}
        if(mask!=0 && (mouse||e.device?.keyboardType!=InputDevice.KEYBOARD_TYPE_ALPHABETIC||e.isFromSource(InputDevice.SOURCE_GAMEPAD)||k>=96)){
            val i=padFor(e);if(i<0)return true
            val p=pads[i]!!
            p.buttons=if(down)p.buttons or mask else p.buttons and mask.inv()
            if(!mouse)pad(i)
            return true
        }
        val key=Keymap.of(k)?:return false
        sendKey(down,key,Keymap.modifiers(e))
        return true
    }
    var lastX=Float.NaN
    var lastY=0f
    fun motion(e:MotionEvent):Boolean{
        if(!active||menu)return false
        fun axis(i:Int)=e.getAxisValue(i)
        if(e.isFromSource(InputDevice.SOURCE_JOYSTICK)){
            fun stick(i:Int)=axis(i).let{if(abs(it)<0.1f)0 else (it*32767).toInt().coerceIn(-32767,32767)}
            val i=padFor(e);if(i<0)return true
            val p=pads[i]!!;val x=p.axes
            x[0]=(max(axis(17),axis(23))*255).toInt()
            x[1]=(max(axis(18),axis(22))*255).toInt()
            x[2]=stick(0);x[3]=-stick(1);x[4]=stick(11);x[5]=-stick(14)
            p.hat=(if(axis(15)<-.5f)4 else if(axis(15)>.5f)8 else 0) or (if(axis(16)<-.5f)1 else if(axis(16)>.5f)2 else 0)
            p.changed=true;return true
        }
        if(e.isFromSource(InputDevice.SOURCE_MOUSE)){
            if(!lastX.isNaN()){dx+=e.x-lastX;dy+=e.y-lastY}
            lastX=e.x;lastY=e.y
            if(e.action==ACTION_SCROLL){val d=(axis(9)*120).toInt();if(web)packet(enc.wheel(d))else engine?.sendWheel(d)}
            if(e.action==ACTION_BUTTON_PRESS||e.action==ACTION_BUTTON_RELEASE)click(e.action==ACTION_BUTTON_PRESS,if(e.actionButton==2)3 else 1)
            return true
        }
        return false
    }
    fun close(reason:String="",terminate:Boolean=!active && !resuming){
        if(closed)return
        closed=true
        confirm?.dismiss()
        queueVideo.release()
        timer?.cancel();padJob?.cancel();mainJob?.cancel()
        engine?.stop();socket?.close()
        VideoOutput.renderer=null
        VideoOutput.surface=null
        (view as? SurfaceViewRenderer)?.release()
        view?.let{a.root.removeView(it)}
        surface?.release();surface=null
        a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        a.player=null
        a.media.paused=false
        val session=cloud
        if(session!=null && terminate){
            val savedToken=a.auth?.service()
            if(savedToken!=null)a.ending=CoroutineScope(Dispatchers.IO).launch{
                val ok=runCatching{cm.stop(session)}.getOrDefault(false)
                if(!ok)withContext(Dispatchers.Main){if(!a.isDestroyed)a.message(a.tr("O servidor não confirmou o fim da sessão.","Session closure was not confirmed."))}
            }
        }
        a.emit("stopped",reason.take(200))
        failure?.let{a.emit("launchFailure",it)}
        if(a.enabled && !a.isFinishing)a.refresh()
    }
}
