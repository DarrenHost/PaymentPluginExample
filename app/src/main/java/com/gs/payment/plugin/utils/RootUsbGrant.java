package com.gs.payment.plugin.utils;

import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.os.IBinder;

import java.lang.reflect.Method;

/**
 * 由 root 通过 app_process 运行的 USB 静默授权辅助程序。
 * 直接调用系统 IUsbManager 的隐藏接口为指定 uid 授予 USB 设备权限，不弹系统授权框。
 *
 * 用法：
 * app_process /system/bin com.gs.payment.plugin.utils.RootUsbGrant <uid> <vendorId> <productId> [packageName]
 */
public class RootUsbGrant {

    public static void main(String[] args) {
        try {
            if (args.length < 3) {
                System.out.println("USAGE: RootUsbGrant <uid> <vendorId> <productId> [packageName]");
                System.out.flush();
                System.exit(2);
                return;
            }
            int uid = Integer.parseInt(args[0]);
            int vendorId = Integer.parseInt(args[1]);
            int productId = Integer.parseInt(args[2]);
            String packageName = args.length > 3 ? args[3] : null;

            bypassHiddenApi();

            Class<?> serviceManagerClass = Class.forName("android.os.ServiceManager");
            Method getService = serviceManagerClass.getDeclaredMethod("getService", String.class);
            getService.setAccessible(true);
            IBinder binder = (IBinder) getService.invoke(null, "usb");
            if (binder == null) {
                System.out.println("ERROR: usb service binder is null");
                System.out.flush();
                System.exit(3);
                return;
            }

            Class<?> stubClass = Class.forName("android.hardware.usb.IUsbManager$Stub");
            Method asInterface = stubClass.getDeclaredMethod("asInterface", IBinder.class);
            asInterface.setAccessible(true);
            Object usbService = asInterface.invoke(null, binder);

            Class<?> iUsbManagerClass = Class.forName("android.hardware.usb.IUsbManager");

            Method getDeviceList = iUsbManagerClass.getDeclaredMethod("getDeviceList", Bundle.class);
            getDeviceList.setAccessible(true);
            Bundle devices = new Bundle();
            getDeviceList.invoke(usbService, devices);
            devices.setClassLoader(UsbDevice.class.getClassLoader());

            Method grantDevicePermission = iUsbManagerClass.getDeclaredMethod(
                    "grantDevicePermission", UsbDevice.class, int.class);
            grantDevicePermission.setAccessible(true);

            boolean granted = false;
            for (String key : devices.keySet()) {
                Object value = devices.get(key);
                if (!(value instanceof UsbDevice)) {
                    continue;
                }
                UsbDevice device = (UsbDevice) value;
                if (vendorId > 0 && device.getVendorId() != vendorId) {
                    continue;
                }
                if (productId > 0 && device.getProductId() != productId) {
                    continue;
                }

                grantDevicePermission.invoke(usbService, device, uid);
                granted = true;
                System.out.println("GRANTED uid=" + uid + " device=" + device.getDeviceName()
                        + " vid=" + device.getVendorId() + " pid=" + device.getProductId());

                if (packageName != null) {
                    setDevicePackageIfPossible(iUsbManagerClass, usbService, device, packageName, uid);
                    setPersistentPermissionIfPossible(iUsbManagerClass, usbService, device, uid);
                }            }

            if (!granted) {
                System.out.println("NO_MATCHING_DEVICE vid=" + vendorId + " pid=" + productId);
                System.out.flush();
                System.exit(4);
                return;
            }
            System.out.flush();
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.out.flush();
            System.exit(1);
        }
    }

    /**
     * 关闭隐藏 API 限制（Android 9+），使反射调用 IUsbManager 可用。
     */
    private static void bypassHiddenApi() {
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntimeClass = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(
                    vmRuntimeClass, new Object[]{"getRuntime", new Class<?>[0]});
            Method setHiddenApiExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntimeClass, new Object[]{"setHiddenApiExemptions", new Class<?>[]{String[].class}});
            Object vmRuntime = getRuntime.invoke(null);
            setHiddenApiExemptions.invoke(vmRuntime, new Object[]{new String[]{"L"}});
        } catch (Throwable ignored) {
            // 部分 ROM 该反射不可用时继续尝试调用，失败由上层回退到系统弹窗
        }
    }

    private static int getUserIdFromUid(int uid) {
        return uid / 100000;
    }

    private static void setDevicePackageIfPossible(
            Class<?> iUsbManagerClass, Object usbService, UsbDevice device,
            String packageName, int uid) {
        int userId = getUserIdFromUid(uid);
        try {
            Method method = iUsbManagerClass.getDeclaredMethod(
                    "setDevicePackage", UsbDevice.class, String.class, int.class);
            method.setAccessible(true);
            method.invoke(usbService, device, packageName, userId);
            System.out.println("DEFAULT_PACKAGE_SET " + packageName);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Method method = iUsbManagerClass.getDeclaredMethod(
                    "setDevicePackage", UsbDevice.class, String.class);
            method.setAccessible(true);
            method.invoke(usbService, device, packageName);
            System.out.println("DEFAULT_PACKAGE_SET " + packageName);
        } catch (Throwable ignored) {
        }
    }

    private static void setPersistentPermissionIfPossible(
            Class<?> iUsbManagerClass, Object usbService, UsbDevice device, int uid) {
        try {
            Class<?> userHandleClass = Class.forName("android.os.UserHandle");
            Method ofMethod = userHandleClass.getDeclaredMethod("of", int.class);
            ofMethod.setAccessible(true);
            Object userHandle = ofMethod.invoke(null, getUserIdFromUid(uid));
            Method method = iUsbManagerClass.getDeclaredMethod(
                    "setDevicePersistentPermission", UsbDevice.class, int.class,
                    userHandleClass, boolean.class);
            method.setAccessible(true);
            method.invoke(usbService, device, uid, userHandle, true);
            System.out.println("PERSISTENT_PERMISSION_SET");
        } catch (Throwable ignored) {
            // Android 14 以下没有该接口，忽略即可
        }
    }
}
