package com.virtualcamera.broker;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;
import android.view.Surface;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * Runs as the shell user through app_process. Registers one 1280x720 camera on the default device
 * with AOSP's virtual_camera service, feeds it from {@link Player} and takes orders, one per line,
 * on the abstract socket "vcam_broker". Every order is answered with a JSON status line.
 * Usage: Broker [front|back]
 */
public final class Broker {
    static final String TAG = "VcamBroker";
    static final int WIDTH = 1280;
    static final int HEIGHT = 720;
    static final int FPS = 30;
    /** Like a real phone: images must be turned 90 degrees clockwise to look upright. */
    static final int SENSOR_ORIENTATION = 90;

    private static final String SERVICE = "android.companion.virtualcamera.IVirtualCameraService";
    private static final String CALLBACK = "android.companion.virtualcamera.IVirtualCameraCallback";
    private static final int FORMAT_RGBA_8888 = 1;

    public static void main(String[] args) throws Exception {
        boolean front = args.length > 0 && args[0].equals("front");
        Looper.prepareMainLooper();
        final Player player = new Player();
        player.start();
        final LocalServerSocket server = new LocalServerSocket("vcam_broker");

        IBinder service = ServiceManager.waitForService("virtual_camera");
        service.linkToDeath(new IBinder.DeathRecipient() {
            @Override public void binderDied() {
                Log.e(TAG, "virtual_camera died");
                System.exit(2);
            }
        }, 0);
        Callback callback = new Callback(player);
        if (!register(service, callback, front ? 0 : 1)) {
            System.out.println("ERROR registerCamera returned false");
            System.exit(1);
        }
        new Thread("vcam-control") {
            @Override public void run() {
                serve(server, player);
            }
        }.start();
        System.out.println("REGISTERED " + cameraId(service, callback) + " " + WIDTH + " " + HEIGHT);
        Looper.loop();
    }

    private static void serve(LocalServerSocket server, Player player) {
        while (true) {
            try {
                LocalSocket socket = server.accept();
                try {
                    socket.setSoTimeout(15000);
                    BufferedReader in = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), "UTF-8"));
                    OutputStream out = socket.getOutputStream();
                    String line;
                    while ((line = in.readLine()) != null) {
                        out.write((player.execute(line) + "\n").getBytes("UTF-8"));
                        out.flush();
                    }
                } finally {
                    socket.close();
                }
            } catch (IOException e) {
                Log.i(TAG, "Control connection ended: " + e.getMessage());
            }
        }
    }

    private static boolean register(IBinder service, IBinder callback, int facing)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeStrongBinder(callback); // token
            data.writeInt(1); // configuration is not null
            int start = begin(data);
            data.writeInt(1); // supportedStreamConfigs.length
            data.writeInt(1); // element is not null
            int stream = begin(data);
            data.writeInt(WIDTH);
            data.writeInt(HEIGHT);
            data.writeInt(FORMAT_RGBA_8888);
            data.writeInt(FPS);
            end(data, stream);
            data.writeStrongBinder(callback);
            data.writeInt(SENSOR_ORIENTATION);
            data.writeInt(facing);
            data.writeInt(0); // perFrameCameraMetadataEnabled
            data.writeInt(0); // cameraCharacteristics = null
            end(data, start);
            data.writeInt(0); // default device
            service.transact(1, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static String cameraId(IBinder service, IBinder token) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeStrongBinder(token);
            service.transact(3, data, reply, 0);
            reply.readException();
            return reply.readString();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static int begin(Parcel p) {
        int start = p.dataPosition();
        p.writeInt(0);
        return start;
    }

    private static void end(Parcel p, int start) {
        int end = p.dataPosition();
        p.setDataPosition(start);
        p.writeInt(end - start);
        p.setDataPosition(end);
    }

    /** Stream events from the service. */
    private static final class Callback extends Binder implements IInterface {
        private final Player player;

        Callback(Player player) {
            this.player = player;
            attachInterface(this, CALLBACK);
        }

        @Override public IBinder asBinder() {
            return this;
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code < 1 || code > 5) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(CALLBACK);
            if (code == 3) { // onStreamConfigured
                int id = data.readInt();
                Surface surface = data.readTypedObject(Surface.CREATOR);
                int width = data.readInt();
                int height = data.readInt();
                Log.i(TAG, "Stream " + id + " " + width + "x" + height);
                player.openStream(id, surface, width, height);
            } else if (code == 5) { // onStreamClosed
                int id = data.readInt();
                Log.i(TAG, "Stream closed " + id);
                player.closeStream(id);
            }
            return true;
        }
    }
}
