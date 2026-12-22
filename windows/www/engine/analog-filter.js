const vertex = `#version 300 es
out vec2 uv;
void main() {
  vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
  uv = vec2(p.x, 1.0 - p.y);
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}`;

const fragment = `#version 300 es
precision highp float;
uniform sampler2D frame;
uniform vec2 pixel;
in vec2 uv;
out vec4 outPixel;
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
  vec3 center = texture(frame, uv).rgb;
  float y = luma(center);
  vec3 chroma = center - y;
  float ySum = y * 4.0, yWeight = 4.0;
  vec3 cSum = chroma * 2.0;
  float cWeight = 2.0;
  float neutralSupport = 0.0, sameSideSupport = 0.0;
  vec3 neutralSum = vec3(0.0);
  float strongestEdge = 0.0;
  for (int j = -1; j <= 1; ++j) {
    for (int i = -1; i <= 1; ++i) {
      if (i == 0 && j == 0) continue;
      vec3 neighbor = texture(frame, uv + vec2(i, j) * pixel).rgb;
      float ny = luma(neighbor);
      vec3 nc = neighbor - ny;
      float edge = abs(y - ny);
      strongestEdge = max(strongestEdge, edge);
      float yw = (1.0 - smoothstep(0.015, 0.095, edge)) * 0.38;
      float sameSide = 1.0 - smoothstep(0.025, 0.14, edge);
      float neutral = 1.0 - smoothstep(0.035, 0.095, length(nc));
      neutralSupport += sameSide * neutral;
      neutralSum += nc * (sameSide * neutral);
      sameSideSupport += sameSide;
      float cw = sameSide *
                 (1.0 - 0.78 * smoothstep(0.05, 0.29, length(nc - chroma)));
      ySum += ny * yw;
      yWeight += yw;
      cSum += nc * cw;
      cWeight += cw;
    }
  }
  // A colored fringe beside a bright edge often stands alone on an otherwise
  // neutral side. Pull its chroma toward that side without moving the luma edge.
  float isolatedChroma = smoothstep(0.045, 0.16, length(chroma));
  float neutralSide = smoothstep(0.55, 0.86, neutralSupport / max(sameSideSupport, 0.001));
  float fringe = 0.86 * isolatedChroma * neutralSide * smoothstep(0.12, 0.30, strongestEdge)
                 * smoothstep(1.0, 2.8, neutralSupport);
  vec3 filteredChroma = mix(cSum / cWeight, neutralSum / max(neutralSupport, 0.001), fringe);
  outPixel = vec4(clamp(filteredChroma + ySum / yWeight, 0.0, 1.0), 1.0);
}`;

export function createAnalogFilter() {
  const surface = new OffscreenCanvas(1, 1);
  const gl = surface.getContext('webgl2', { alpha: false, antialias: false, depth: false });
  if (!gl) return null;
  const program = gl.createProgram();
  const shaders = [];
  try {
    for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
      const shader = gl.createShader(type);
      shaders.push(shader);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(shader));
      gl.attachShader(program, shader);
    }
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(program));
  } finally {
    for (const shader of shaders) gl.deleteShader(shader);
  }

  gl.useProgram(program);
  gl.uniform1i(gl.getUniformLocation(program, 'frame'), 0);
  const pixel = gl.getUniformLocation(program, 'pixel');
  const texture = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, texture);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  let width = 0, height = 0;

  return (image, target) => {
    if (gl.isContextLost()) return false;
    if (width !== image.width || height !== image.height) {
      width = surface.width = image.width;
      height = surface.height = image.height;
      gl.viewport(0, 0, width, height);
      gl.uniform2f(pixel, 1 / width, 1 / height);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
    }
    gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, width, height, gl.RGBA, gl.UNSIGNED_BYTE, image.data);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
    target.drawImage(surface, 0, 0);
    return true;
  };
}
