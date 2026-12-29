//! Certificates are checked by Android itself, which the verifier reaches
//! through the app's context. `Tls.kt` hands it over at start.

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject};
use jni::{jni_mangle, EnvUnowned};

#[jni_mangle("dev.oryxisandroid.Tls")]
pub fn init<'caller>(mut env: EnvUnowned<'caller>, _class: JClass<'caller>, context: JObject<'caller>) {
    env.with_env(|env| rustls_platform_verifier::android::init_with_env(env, context))
        .resolve::<ThrowRuntimeExAndDefault>();
}
