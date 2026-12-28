import file from '@system.file'

const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
const lookup = new Uint8Array(128)
for (let i=0;i<alphabet.length;i++) lookup[alphabet.charCodeAt(i)]=i+1
const limit = 98304
const KEY_LIMIT = 1024

function jpegOk(bytes) {
  return !!bytes && bytes.length >= 4 && bytes[0] === 255 && bytes[1] === 216 &&
    bytes[bytes.length-2] === 255 && bytes[bytes.length-1] === 217
}

export function receiver() {
  let key=null, keyId=0
  let id, count, next, offset, buffer, base, skip
  function reset() { id = null; buffer = null; next = 0; offset = 0; base = 0; skip = 0 }
  reset()
  return {
    reset,
    expand(item) {
      if (!item || typeof item.data!=="string" || item.data.length>4096) return null
      const skip=item.skip
      if (!(skip>=0 && skip<=KEY_LIMIT && skip%1===0)) return null
      if (skip && (!key || item.base!==keyId || skip>key.length)) return null
      const result=new Uint8Array(skip+Math.floor(item.data.length*3/4))
      if(skip) result.set(key.subarray(0,skip))
      let n=skip,bits=0,value=0
      for(let i=0;i<item.data.length;i++) {
        const c=item.data.charCodeAt(i)
        if(c===61) break
        const d=(lookup[c]||0)-1
        if(d<0) return null
        value=(value<<6)|d
        bits+=6
        if(bits>=8){bits-=8;result[n++]=value>>bits;value&=(1<<bits)-1}
      }
      if(!jpegOk(result.subarray(0,n))) return null
      if(!skip){key=result.slice(0,Math.min(n,KEY_LIMIT));keyId=item.id}
      return result.subarray(0,n)
    },
    add(f) {
      if (typeof f.id !== 'number' || typeof f.data !== 'string' || !f.data.length ||
          f.data.length > 4096 || f.data.length % 4 || !(f.n >= 1 && f.n <= 64 && f.n % 1 === 0)) return null
      if (f.skip !== undefined && !(f.skip >= 0 && f.skip <= KEY_LIMIT && f.skip % 1 === 0)) return null
      if (f.i === 0) {
        reset()
        count = f.n
        id = f.id
        base = f.base || 0
        skip = f.skip || 0
        // Every non-final chunk sent by FramePump has the same length.
        buffer = new Uint8Array(Math.min(limit, f.n * f.data.length * 3 / 4))
      }
      if (!buffer || f.id !== id || count !== f.n || next !== f.i) return null
      let bits = 0, value = 0
      for (let i = 0; i < f.data.length; i++) {
        const ch = f.data.charAt(i)
        if (ch === '=') break
        const digit = (lookup[f.data.charCodeAt(i)] || 0) - 1
        if (digit < 0) { reset(); return null }
        value = (value << 6) | digit
        bits += 6
        if (bits >= 8) {
          bits -= 8
          if (offset >= buffer.length) { reset(); return null }
          buffer[offset++] = value >> bits
          value &= (1 << bits) - 1
        }
      }
      next++
      if (next !== count) return null
      let result = null
      if (offset >= 4) {
        const done = buffer.subarray(0,offset)
        if (skip) {
          if (key && base === keyId && skip <= key.length) {
            const merged = new Uint8Array(skip + offset)
            merged.set(key.subarray(0, skip))
            merged.set(done, skip)
            if (jpegOk(merged)) result = merged
          }
        } else if (jpegOk(done)) {
          // A completed full frame is also a valid delta base for subsequent batches.
          result = done
          key = done.slice(0, Math.min(done.length, KEY_LIMIT))
          keyId = id
        }
      }
      reset()
      return result
    }
  }
}

export function discard(uri) {
  if (uri) file.delete({uri, fail:()=>{}})
}

export function writer() {
  const session = Date.now()
  let serial = 0
  return (buffer, success, fail) => {
    const uri = 'internal://cache/bandcam-' + session + '-' + (++serial) + '.jpg'
    const failed = () => { discard(uri); fail() }
    try {
      file.writeArrayBuffer({uri, buffer, append:false, success:()=>success(uri), fail:failed})
    } catch (e) { failed() }
  }
}
