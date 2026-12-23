use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use anyhow::{anyhow, bail, Result};
use serde_json::Value;
use std::{
    io::{Read, Write},
    net::{Shutdown, TcpStream},
    time::Duration,
};

pub const MAX_FRAME: usize = 1024 * 1024;
pub const TYPE_JSON: u8 = 1;
pub const TYPE_BINARY: u8 = 2;

pub struct Frame {
    pub ftype: u8,
    pub payload: Vec<u8>,
}

fn nonce_for(counter: u64) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[4..].copy_from_slice(&counter.to_be_bytes());
    nonce
}

fn parse_frame(bytes: &[u8]) -> Result<Frame> {
    if bytes.len() < 5 {
        bail!("short frame");
    }
    let ftype = bytes[0];
    let len = u32::from_be_bytes([bytes[1], bytes[2], bytes[3], bytes[4]]) as usize;
    if bytes.len() != 5 + len {
        bail!("frame length mismatch");
    }
    Ok(Frame {
        ftype,
        payload: bytes[5..].to_vec(),
    })
}

pub struct FrameReader {
    stream: TcpStream,
    cipher: Option<Aes256Gcm>,
    counter: u64,
}

impl FrameReader {
    pub fn new(stream: TcpStream) -> Self {
        Self {
            stream,
            cipher: None,
            counter: 0,
        }
    }

    pub fn set_cipher(&mut self, key: &[u8]) -> Result<()> {
        self.cipher = Some(Aes256Gcm::new_from_slice(key).map_err(|_| anyhow!("bad key"))?);
        self.counter = 0;
        Ok(())
    }

    pub fn read_frame(&mut self) -> Result<Frame> {
        if let Some(cipher) = &self.cipher {
            let mut len_bytes = [0u8; 4];
            self.stream.read_exact(&mut len_bytes)?;
            let len = u32::from_be_bytes(len_bytes) as usize;
            if len == 0 || len > MAX_FRAME + 64 {
                bail!("bad encrypted record length {len}");
            }
            let mut sealed = vec![0u8; len];
            self.stream.read_exact(&mut sealed)?;
            let nonce = nonce_for(self.counter);
            self.counter += 1;
            let plain = cipher
                .decrypt(Nonce::from_slice(&nonce), sealed.as_ref())
                .map_err(|_| anyhow!("decryption failed"))?;
            parse_frame(&plain)
        } else {
            let mut header = [0u8; 5];
            self.stream.read_exact(&mut header)?;
            let ftype = header[0];
            let len = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
            if len > MAX_FRAME {
                bail!("frame too large");
            }
            let mut payload = vec![0u8; len];
            self.stream.read_exact(&mut payload)?;
            Ok(Frame { ftype, payload })
        }
    }

    pub fn read_json(&mut self) -> Result<Value> {
        let frame = self.read_frame()?;
        if frame.ftype != TYPE_JSON {
            bail!("expected a JSON frame, got {}", frame.ftype);
        }
        Ok(serde_json::from_slice(&frame.payload)?)
    }

    pub fn shutdown(&self) {
        let _ = self.stream.shutdown(Shutdown::Both);
    }
}

pub struct FrameWriter {
    stream: TcpStream,
    cipher: Option<Aes256Gcm>,
    counter: u64,
}

impl FrameWriter {
    pub fn new(stream: TcpStream) -> Self {
        Self {
            stream,
            cipher: None,
            counter: 0,
        }
    }

    pub fn set_cipher(&mut self, key: &[u8]) -> Result<()> {
        self.cipher = Some(Aes256Gcm::new_from_slice(key).map_err(|_| anyhow!("bad key"))?);
        self.counter = 0;
        Ok(())
    }

    pub fn write_frame(&mut self, ftype: u8, payload: &[u8]) -> Result<()> {
        if payload.len() > MAX_FRAME {
            bail!("frame too large");
        }
        let mut inner = Vec::with_capacity(5 + payload.len());
        inner.push(ftype);
        inner.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        inner.extend_from_slice(payload);

        if let Some(cipher) = &self.cipher {
            let nonce = nonce_for(self.counter);
            self.counter += 1;
            let sealed = cipher
                .encrypt(Nonce::from_slice(&nonce), inner.as_ref())
                .map_err(|_| anyhow!("encryption failed"))?;
            self.stream.write_all(&(sealed.len() as u32).to_be_bytes())?;
            self.stream.write_all(&sealed)?;
        } else {
            self.stream.write_all(&inner)?;
        }
        self.stream.flush()?;
        Ok(())
    }

    pub fn write_json(&mut self, value: &Value) -> Result<()> {
        self.write_frame(TYPE_JSON, &serde_json::to_vec(value)?)
    }

    pub fn write_binary(&mut self, header: &Value, data: &[u8]) -> Result<()> {
        let header_bytes = serde_json::to_vec(header)?;
        if header_bytes.len() > 255 {
            bail!("binary header too long");
        }
        let mut payload = Vec::with_capacity(1 + header_bytes.len() + data.len());
        payload.push(header_bytes.len() as u8);
        payload.extend_from_slice(&header_bytes);
        payload.extend_from_slice(data);
        self.write_frame(TYPE_BINARY, &payload)
    }

    pub fn shutdown(&self) {
        let _ = self.stream.shutdown(Shutdown::Both);
    }
}

pub struct Connection {
    pub reader: FrameReader,
    pub writer: FrameWriter,
}

impl Connection {
    pub fn new(stream: TcpStream) -> Result<Self> {
        stream.set_nodelay(true)?;
        stream.set_read_timeout(Some(Duration::from_secs(300)))?;
        stream.set_write_timeout(Some(Duration::from_secs(30)))?;
        let reader_stream = stream.try_clone()?;
        Ok(Self {
            reader: FrameReader::new(reader_stream),
            writer: FrameWriter::new(stream),
        })
    }

    pub fn enable_encryption(&mut self, read_key: &[u8], write_key: &[u8]) -> Result<()> {
        self.reader.set_cipher(read_key)?;
        self.writer.set_cipher(write_key)?;
        Ok(())
    }

    pub fn read_json(&mut self) -> Result<Value> {
        self.reader.read_json()
    }

    pub fn write_json(&mut self, value: &Value) -> Result<()> {
        self.writer.write_json(value)
    }

    pub fn split(self) -> (FrameReader, FrameWriter) {
        (self.reader, self.writer)
    }
}
