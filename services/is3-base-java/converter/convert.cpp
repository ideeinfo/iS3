// 将工程静态 FBX 按原件构件及三角面转换成米制、Y 向上的自包含 GLB。
#include "ufbx.h"
#include "json.hpp"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#if defined(__linux__)
#include <sys/resource.h>
#endif

using Json = nlohmann::json;
using Vec3 = std::array<float, 3>;
constexpr size_t maxOutput = 64u << 20;
constexpr size_t maxIndicesPerPart = 6u << 20;
constexpr char converter[] = "ufbx-0.23.1/is3-glb-1";

struct Bounds {
    Vec3 min{}, max{};
    bool empty = true;
    void add(Vec3 p) {
        for (size_t k = 0; k < 3; ++k) {
            if (!std::isfinite(p[k])) throw std::runtime_error("构件含非有限坐标");
            min[k] = empty ? p[k] : std::min(min[k], p[k]);
            max[k] = empty ? p[k] : std::max(max[k], p[k]);
        }
        empty = false;
    }
};

Vec3 vec(ufbx_vec3 p) { return {float(p.x), float(p.y), float(p.z)}; }
std::string str(ufbx_string value) { return std::string(value.data, value.length); }
struct Vertex { Vec3 position, normal; std::array<float, 2> uv; };
static_assert(sizeof(Vertex) == 32);

struct Gltf {
    Json document = {{"asset", {{"version","2.0"}, {"generator",converter}}}, {"scene",0},
        {"buffers",Json::array()}, {"bufferViews",Json::array()}, {"accessors",Json::array()},
        {"nodes",Json::array()}, {"meshes",Json::array()}, {"materials",Json::array()}};
    Json roots = Json::array(), components = Json::object();
    std::ofstream buffer;
    size_t bytes = 0, triangles = 0;
    Bounds bounds;

    explicit Gltf(const std::string &path) : buffer(path, std::ios::binary) {
        buffer.exceptions(std::ios::badbit | std::ios::failbit);
    }
    size_t append(const char *name, Json value) {
        auto &items = document.at(name);
        items.push_back(std::move(value));
        return items.size() - 1;
    }
    size_t writeView(const void *data, size_t size, unsigned target, unsigned stride = 0) {
        while (bytes % 4) { buffer.put(0); ++bytes; }
        if (bytes + size > maxOutput) throw std::runtime_error("转换产物超过 64 MiB");
        Json view = {{"buffer",0},{"byteOffset",bytes},{"byteLength",size},{"target",target}};
        if (stride) view["byteStride"] = stride;
        buffer.write(static_cast<const char *>(data), size);
        bytes += size;
        return append("bufferViews",std::move(view));
    }
    size_t accessor(size_t view, unsigned offset, unsigned type, size_t count, const char *shape, const Bounds *b = nullptr) {
        Json a = {{"bufferView",view},{"byteOffset",offset},{"componentType",type},{"count",count},{"type",shape}};
        if (b) { a["min"] = b->min; a["max"] = b->max; }
        return append("accessors",std::move(a));
    }
    Json primitive(const ufbx_node &node, const ufbx_mesh_part &part) {
        const auto &mesh = *node.mesh;
        if (part.num_triangles > maxIndicesPerPart / 3) throw std::runtime_error("单个构件超过转换内存配额");
        std::vector<Vertex> vertices;
        vertices.reserve(part.num_triangles * 3);
        std::vector<uint32_t> face(mesh.max_face_triangles * 3);
        Bounds local;
        for (auto faceIndex : part.face_indices) {
            unsigned count = ufbx_triangulate_face(face.data(), face.size(), &mesh, mesh.faces[faceIndex]);
            for (unsigned i=0; i<count*3; ++i) {
                auto index = face[i];
                auto p = ufbx_get_vertex_vec3(&mesh.vertex_position, index);
                auto n = ufbx_get_vertex_vec3(&mesh.vertex_normal, index);
                auto uv = mesh.vertex_uv.exists ? ufbx_get_vertex_vec2(&mesh.vertex_uv, index) : ufbx_vec2{};
                local.add(vec(p));
                bounds.add(vec(ufbx_transform_position(&node.geometry_to_world, p)));
                vertices.push_back({vec(p), vec(n), {float(uv.x),float(1.0-uv.y)}});
            }
        }
        std::vector<uint32_t> indices(vertices.size());
        ufbx_vertex_stream stream{vertices.data(), vertices.size(), sizeof(Vertex)};
        ufbx_error error{};
        const size_t count = ufbx_generate_indices(&stream, 1, indices.data(), indices.size(), nullptr, &error);
        if (!count) throw std::runtime_error("构件顶点索引生成失败");
        size_t v = writeView(vertices.data(), count*sizeof(Vertex), 34962, sizeof(Vertex));
        Json attributes = {{"POSITION",accessor(v,0,5126,count,"VEC3",&local)},{"NORMAL",accessor(v,12,5126,count,"VEC3")}};
        if (mesh.vertex_uv.exists) attributes["TEXCOORD_0"] = accessor(v,24,5126,count,"VEC2");
        size_t view;
        unsigned type;
        if (count <= 65535) {
            std::vector<uint16_t> small(indices.begin(),indices.end());
            view = writeView(small.data(), small.size()*sizeof(uint16_t), 34963);
            type = 5123;
        } else {
            view = writeView(indices.data(), indices.size()*sizeof(uint32_t), 34963);
            type = 5125;
        }
        triangles += indices.size()/3;
        Json result = {{"attributes",std::move(attributes)},{"indices",accessor(view,0,type,indices.size(),"SCALAR")}};
        if (part.index < node.materials.count && node.materials[part.index]) {
            result["material"] = node.materials[part.index]->typed_id;
        }
        return result;
    }

    void addNode(const ufbx_node &node) {
        if (!node.mesh || !node.mesh->num_triangles) return;
        Json primitives = Json::array();
        for (const auto &part : node.mesh->material_parts)
            if (part.num_triangles) primitives.push_back(primitive(node,part));
        if (primitives.empty()) return;
        std::string name = str(node.name);
        std::string key = name;
        if (const auto *prop = ufbx_find_prop(&node.props, "objectId"); prop && prop->value_str.length)
            key = str(prop->value_str);
        if (key.empty() || components.contains(key)) key += "#" + std::to_string(node.element_id);
        components[key] = key;
        Json matrix = Json::array();
        for (int i=0; i<4; ++i) {
            const auto col = node.geometry_to_world.cols[i];
            for (double value : {col.x, col.y, col.z}) matrix.push_back(value);
            matrix.push_back(i == 3 ? 1 : 0);
        }
        auto meshIndex = append("meshes",{{"name",name},{"primitives",std::move(primitives)}});
        roots.push_back(append("nodes",{{"name",name},{"mesh",meshIndex},{"matrix",std::move(matrix)},
            {"extras",{{"objectId",key},{"customModelId",key}}}}));
    }

    void save(const std::string &binary, const std::string &output) {
        if (!triangles) throw std::runtime_error("原件中没有可转换的工程网格");
        document["scenes"] = Json::array({{{"nodes",roots}}});
        document["buffers"].push_back({{"byteLength",bytes}});
        if (document["materials"].empty()) document.erase("materials");
        while (bytes%4) { buffer.put(0); ++bytes; }
        buffer.close();
        auto json = document.dump();
        while (json.size()%4) json += ' ';
        const size_t length = 28 + json.size() + bytes;
        if (length > maxOutput) throw std::runtime_error("转换产物超过 64 MiB");
        std::ofstream file(output, std::ios::binary);
        file.exceptions(std::ios::badbit | std::ios::failbit);
        auto word = [&](uint32_t v) { file.write(reinterpret_cast<const char *>(&v),4); };
        word(0x46546c67); word(2); word(length);
        word(json.size()); word(0x4e4f534a); file.write(json.data(),json.size());
        word(bytes); word(0x004e4942);
        std::ifstream input(binary,std::ios::binary);
        file << input.rdbuf();
    }
};

int main(int argc, char **argv) {
    if (argc != 5) return 2;
    try {
#if defined(__linux__)
        // 解析、索引与序列化共享同一进程上限，给并行提供 HTTP 服务的 JVM 留出空间。
        constexpr rlim_t budget = 256u << 20;
        struct rlimit memory{budget, budget};
        if (setrlimit(RLIMIT_AS, &memory) != 0) throw std::runtime_error("无法启用模型转换内存上限");
#endif
        ufbx_load_opts opts{};
        opts.file_format = UFBX_FILE_FORMAT_FBX;
        opts.target_axes = ufbx_axes_right_handed_y_up;
        opts.target_unit_meters = 1.0;
        opts.generate_missing_normals = true;
        opts.ignore_animation = true;
        opts.temp_allocator.memory_limit = 192u << 20;
        opts.result_allocator.memory_limit = 224u << 20;
        ufbx_error error{};
        std::unique_ptr<ufbx_scene,decltype(&ufbx_free_scene)> scene(ufbx_load_file(argv[1],&opts,&error),ufbx_free_scene);
        if (!scene) throw std::runtime_error("FBX 原件解析失败：" + str(error.description));
        std::string binary = std::string(argv[2])+".bin";
        Gltf gltf(binary);
        for (const auto *m : scene->materials) {
            const auto &map = m->pbr.base_color.has_value ? m->pbr.base_color : m->fbx.diffuse_color;
            auto c = map.has_value ? vec(map.value_vec3) : Vec3{0.78f,0.79f,0.80f};
            Json color = Json::array();
            for (float v : c) color.push_back(std::clamp(v,0.f,1.f));
            color.push_back(1.0);
            gltf.append("materials",{{"name",str(m->name)},{"doubleSided",true},
                {"pbrMetallicRoughness",{{"baseColorFactor",color},{"roughnessFactor",0.75},{"metallicFactor",0.0}}}});
        }
        for (const auto *node : scene->nodes) gltf.addNode(*node);
        scene.reset();
        gltf.save(binary,argv[2]);
        std::filesystem::remove(binary);
        std::ofstream receipt(argv[3]); receipt.exceptions(std::ios::badbit | std::ios::failbit);
        receipt << Json{{"sourceSha256",argv[4]},{"converter",converter},{"components",gltf.components},
            {"meshes",gltf.roots.size()},{"triangles",gltf.triangles},{"boundsMeters",{gltf.bounds.min,gltf.bounds.max}}};
        return 0;
    } catch (const std::exception &e) { std::cerr << e.what() << '\n'; return 1; }
}
