//! JNI bridge for ro.talktext.LocalAsr: tinyasr (live recognition) and tinylid (Romanian or Russian?).
//! Handles are raw pointers kept as Java longs. Models outlive their sessions: Java frees sessions first.

use jni::objects::{JClass, JFloatArray, JObjectArray, JString};
use jni::sys::{jfloat, jint, jlong, jstring};
use jni::JNIEnv;
use std::time::Instant;
use tinyasr::{Event, Models, Options, Session, Word};

/// A live session and the text it has written so far.
struct Live {
    session: Session<'static>,
    committed: String,
    partial: String,
    buf: Vec<f32>,
}

fn path(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(|s| s.into())
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn append(out: &mut String, words: &[Word]) {
    for w in words {
        if !out.is_empty() && !w.join && !out.ends_with(['\n', ' ']) {
            out.push(' ');
        }
        out.push_str(&w.text);
    }
}

impl Live {
    fn apply(&mut self, events: Vec<Event>) {
        for e in events {
            match e {
                Event::Commit(words) => {
                    append(&mut self.committed, &words);
                    self.partial.clear();
                }
                Event::Replace(words) => {
                    self.committed.clear();
                    append(&mut self.committed, &words);
                    self.partial.clear();
                }
                Event::Partial { open, tail } => {
                    self.partial.clear();
                    append(&mut self.partial, &open);
                    append(&mut self.partial, &tail);
                }
                Event::Eou { .. } => {}
            }
        }
    }

    fn text(&self) -> String {
        let mut t = self.committed.clone();
        if !self.partial.is_empty() {
            if !t.is_empty() {
                t.push(' ');
            }
            t.push_str(&self.partial);
        }
        t
    }
}

/// Loads a recognizer (.tzf) and the voice detector (silero_vad.onnx), both uncompressed. 0 on failure.
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_load(mut env: JNIEnv, _c: JClass, asr: JString, vad: JString, threads: jint) -> jlong {
    let (Some(asr), Some(vad)) = (path(&mut env, &asr), path(&mut env, &vad)) else { return 0 };
    match Models::load_file(asr, vad) {
        Ok(mut m) => {
            m.set_threads(threads.max(1) as usize);
            Box::into_raw(Box::new(m)) as jlong
        }
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_free(_env: JNIEnv, _c: JClass, m: jlong) {
    if m != 0 {
        drop(unsafe { Box::from_raw(m as *mut Models) });
    }
}

/// A live session in one language ("ro", "ru"). context: your dictionary words, one per line (may be empty). 0 on failure.
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_start(mut env: JNIEnv, _c: JClass, m: jlong, lang: JString, context: JString) -> jlong {
    if m == 0 {
        return 0;
    }
    let models: &'static Models = unsafe { &*(m as *const Models) };
    let Some(lang) = path(&mut env, &lang) else { return 0 };
    let t0 = Instant::now();
    let opt = Options { clock: Some(Box::new(move || t0.elapsed().as_secs_f64())), ..Options::default() };
    let Ok(mut session) = Session::new(models, &lang, opt) else { return 0 };
    if let Some(ctx) = path(&mut env, &context) {
        let phrases: Vec<&str> = ctx.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
        if !phrases.is_empty() {
            session.set_context_phrases(&phrases, tinyasr::DEFAULT_CONTEXT_SCORE);
        }
    }
    Box::into_raw(Box::new(Live { session, committed: String::new(), partial: String::new(), buf: Vec::new() })) as jlong
}

/// Feeds 16 kHz mono audio (-1..1) and returns the whole text so far: final words, then the ones not final yet.
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_push(mut env: JNIEnv, _c: JClass, s: jlong, pcm: JFloatArray, n: jint) -> jstring {
    if s == 0 {
        return std::ptr::null_mut();
    }
    let live = unsafe { &mut *(s as *mut Live) };
    let n = n.max(0) as usize;
    live.buf.resize(n, 0.0);
    if env.get_float_array_region(&pcm, 0, &mut live.buf[..n]).is_err() {
        return std::ptr::null_mut();
    }
    let buf = std::mem::take(&mut live.buf);
    let events = live.session.push(&buf[..n]);
    live.buf = buf;
    live.apply(events);
    let t = live.text();
    jstr(&mut env, &t)
}

/// Ends the session: the final text. The session stays allocated until close().
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_finish(mut env: JNIEnv, _c: JClass, s: jlong) -> jstring {
    if s == 0 {
        return std::ptr::null_mut();
    }
    let live = unsafe { &mut *(s as *mut Live) };
    let events = live.session.finish();
    live.apply(events);
    live.partial.clear();
    let t = live.committed.clone();
    jstr(&mut env, &t)
}

#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_close(_env: JNIEnv, _c: JClass, s: jlong) {
    if s != 0 {
        drop(unsafe { Box::from_raw(s as *mut Live) });
    }
}

/// Loads tinylid (.bin, uncompressed) with the voice detector, so only speech is heard. 0 on failure.
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_lidLoad(mut env: JNIEnv, _c: JClass, lid: JString, vad: JString) -> jlong {
    let (Some(lid), Some(vad)) = (path(&mut env, &lid), path(&mut env, &vad)) else { return 0 };
    let Ok(mut m) = tinyasr::lid::Model::from_file(lid) else { return 0 };
    let Ok(v) = std::fs::read(vad) else { return 0 };
    if m.set_vad(&v).is_err() {
        return 0;
    }
    Box::into_raw(Box::new(m)) as jlong
}

/// Which of the candidates the speech is in, as "ro:0.93"; null when there is no speech yet.
#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_detect(mut env: JNIEnv, _c: JClass, lid: jlong, pcm: JFloatArray, n: jint, candidates: JObjectArray) -> jstring {
    if lid == 0 {
        return std::ptr::null_mut();
    }
    let model = unsafe { &*(lid as *const tinyasr::lid::Model) };
    let n = n.max(0) as usize;
    let mut audio = vec![0.0f32; n];
    if env.get_float_array_region(&pcm, 0, &mut audio).is_err() {
        return std::ptr::null_mut();
    }
    let count = env.get_array_length(&candidates).unwrap_or(0);
    let mut langs = Vec::new();
    for i in 0..count {
        if let Ok(o) = env.get_object_array_element(&candidates, i) {
            let s = JString::from(o);
            if let Some(l) = path(&mut env, &s) {
                langs.push(l);
            }
        }
    }
    let refs: Vec<&str> = langs.iter().map(String::as_str).collect();
    match model.detect(&audio, &refs) {
        Some((lang, p)) => {
            let s = format!("{}:{:.3}", lang, p as jfloat);
            jstr(&mut env, &s)
        }
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ro_talktext_LocalAsr_lidFree(_env: JNIEnv, _c: JClass, lid: jlong) {
    if lid != 0 {
        drop(unsafe { Box::from_raw(lid as *mut tinyasr::lid::Model) });
    }
}
