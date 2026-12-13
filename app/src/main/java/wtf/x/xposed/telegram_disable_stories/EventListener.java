package wtf.x.xposed.telegram_disable_stories;

import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

public class EventListener implements IXposedHookLoadPackage {
    private static final String LOG_TAG = "[DisableStories] ";
    private static final XC_MethodHook RETURN_FALSE = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            param.setResult(false);
        }
    };
    private static final XC_MethodHook RETURN_EMPTY_LIST = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            // Callers may modify the result, so do not share an empty list.
            param.setResult(new ArrayList<>());
        }
    };

    @Override
    public void handleLoadPackage(final LoadPackageParam aparam) {
        if (!"org.telegram.messenger".equals(aparam.packageName)) {
            return;
        }

        ClassLoader loader = aparam.classLoader;
        Class<?> messagesController = findClass("org.telegram.messenger.MessagesController", loader);
        if (messagesController != null) {
            hookMethods(messagesController, "storiesEnabled", boolean.class, RETURN_FALSE);
            hookMethods(messagesController, "storyEntitiesAllowed", boolean.class, RETURN_FALSE);
            hookMethods(messagesController, "newsFeedAllowed", boolean.class, RETURN_FALSE);
        }

        if (!aparam.packageName.equals(aparam.processName)) {
            return;
        }

        try {
            Class<?> dialogsActivity = findClass("org.telegram.ui.DialogsActivity", loader);
            if (dialogsActivity != null && messagesController != null) {
                hookNamedStories(loader);
                hookStoryButton(dialogsActivity, "floatingButtonStories");
                return;
            }

            TelegramUiLocator targets = TelegramUiLocator.find(apkPaths(aparam.appInfo));
            if (messagesController == null) {
                hookCheck(loader, targets, TelegramUiLocator.NEWS, false);
                hookCheck(loader, targets, TelegramUiLocator.POSTING, false);
                hookCheck(loader, targets, TelegramUiLocator.ENTITIES, false);
                hookCheck(loader, targets, TelegramUiLocator.ENTITIES, true);
            }

            TelegramUiLocator.StoryTarget target = targets.storyTarget();
            if (target == null) {
                XposedBridge.log(LOG_TAG + "No unique Story visibility method");
                return;
            }
            dialogsActivity = XposedHelpers.findClass(target.className, loader);
            XposedHelpers.findAndHookMethod(dialogsActivity, target.methodName, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // Leave the initially hidden Story row and its layout state untouched.
                    param.setResult(null);
                }
            });
            XposedBridge.log(LOG_TAG + "Story visibility: " + target.className + "." + target.methodName);

            Class<?> storiesController = XposedHelpers.findClass(target.controllerName, loader);
            for (String name : target.controllerChecks) {
                XposedHelpers.findAndHookMethod(storiesController, name, RETURN_FALSE);
            }
            String button = targets.storyButton(target.className);
            if (button != null) {
                hookStoryButton(dialogsActivity, button);
            } else {
                hookStoryButtonByLabel(dialogsActivity, loader);
            }
        } catch (Throwable error) {
            XposedBridge.log(LOG_TAG + "Could not install Telegram UI hooks: " + error);
            XposedBridge.log(error);
        }
    }

    private static void hookCheck(ClassLoader loader, TelegramUiLocator targets, String key, boolean takesUser) {
        TelegramUiLocator.Check check = targets.findCheck(key, takesUser);
        if (check == null) {
            XposedBridge.log(LOG_TAG + "No unique check for " + key);
            return;
        }
        try {
            Class<?> controller = XposedHelpers.findClass(check.className, loader);
            if (takesUser) {
                Class<?> user = XposedHelpers.findClass(TelegramUiLocator.USER_CLASS, loader);
                XposedHelpers.findAndHookMethod(controller, check.methodName, user, RETURN_FALSE);
            } else {
                XposedHelpers.findAndHookMethod(controller, check.methodName, RETURN_FALSE);
            }
            XposedBridge.log(LOG_TAG + key + ": " + check.className + "." + check.methodName);
        } catch (Throwable error) {
            XposedBridge.log(LOG_TAG + "Could not hook " + key + ": " + error);
        }
    }

    private static void hookNamedStories(ClassLoader loader) {
        Class<?> controller = findClass("org.telegram.ui.Stories.StoriesController", loader);
        for (String name : new String[]{"hasStories", "hasSelfStories", "hasOnlySelfStories", "hasHiddenStories", "canPostStories"}) {
            hookMethods(controller, name, boolean.class, RETURN_FALSE);
        }
        // Some UI paths read the lists directly instead of checking hasStories().
        hookMethods(controller, "getDialogListStories", ArrayList.class, RETURN_EMPTY_LIST);
        hookMethods(controller, "getHiddenList", ArrayList.class, RETURN_EMPTY_LIST);
    }

    private static String[] apkPaths(ApplicationInfo appInfo) {
        ArrayList<String> paths = new ArrayList<>();
        paths.add(appInfo.sourceDir);
        if (Build.VERSION.SDK_INT >= 21 && appInfo.splitSourceDirs != null) {
            for (String path : appInfo.splitSourceDirs) {
                paths.add(path);
            }
        }
        return paths.toArray(new String[0]);
    }

    private static Class<?> findClass(String name, ClassLoader classLoader) {
        try {
            return XposedHelpers.findClass(name, classLoader);
        } catch (Throwable error) {
            XposedBridge.log(LOG_TAG + "Skipping " + name + ": " + error);
            return null;
        }
    }

    private static void hookMethods(Class<?> targetClass, String name, Class<?> returnType, XC_MethodHook callback) {
        if (targetClass == null) {
            return;
        }

        int hookedCount = 0;
        try {
            for (Method method : targetClass.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getReturnType() != returnType) {
                    continue;
                }

                try {
                    XposedBridge.hookMethod(method, callback);
                    hookedCount++;
                } catch (Throwable error) {
                    XposedBridge.log(LOG_TAG + "Could not hook " + method + ": " + error);
                }
            }
        } catch (Throwable error) {
            XposedBridge.log(LOG_TAG + "Could not inspect " + targetClass.getName() + ": " + error);
        }
        XposedBridge.log(LOG_TAG + targetClass.getName() + "." + name + ": " + hookedCount + " hooked");
    }

    private static void hookStoryButton(Class<?> dialogsActivity, String fieldName) throws NoSuchFieldException {
        Field field = dialogsActivity.getDeclaredField(fieldName);
        field.setAccessible(true);
        hookMethods(dialogsActivity, "createView", View.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws IllegalAccessException {
                if (!param.hasThrowable()) {
                    Object button = field.get(param.thisObject);
                    if (button instanceof View) {
                        removeStoryButton((View) button);
                    }
                }
            }
        });
    }

    private static void hookStoryButtonByLabel(Class<?> dialogsActivity, ClassLoader classLoader) {
        final Class<?> localeController = XposedHelpers.findClass("org.telegram.messenger.LocaleController", classLoader);
        final Class<?> stringResources = XposedHelpers.findClass("org.telegram.messenger.R$string", classLoader);
        final int labelId = XposedHelpers.getStaticIntField(stringResources, "StoryPrivacyButtonPost");
        XC_MethodHook hideStoryButton = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (param.hasThrowable()) {
                    return;
                }
                CharSequence label = (CharSequence) XposedHelpers.callStaticMethod(localeController, "getString", labelId);
                if (TextUtils.isEmpty(label)) {
                    XposedBridge.log(LOG_TAG + "Missing Story post button label");
                    return;
                }
                for (Field field : dialogsActivity.getDeclaredFields()) {
                    if (!View.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    View button = (View) field.get(param.thisObject);
                    if (button == null || !TextUtils.equals(label, button.getContentDescription())) {
                        continue;
                    }
                    removeStoryButton(button);
                }
            }
        };
        hookMethods(dialogsActivity, "createView", View.class, hideStoryButton);
    }

    private static void removeStoryButton(View button) {
        // Detaching survives Telegram's later visibility animations.
        if (button.getParent() instanceof ViewGroup) {
            ((ViewGroup) button.getParent()).removeView(button);
            XposedBridge.log(LOG_TAG + "Removed Story post button");
        }
        button.setVisibility(View.GONE);
    }
}
