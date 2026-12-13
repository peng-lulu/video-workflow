import { Play, Sparkles, Zap, LayoutGrid, LayoutTemplate, ArrowRight, TrendingUp, Users, Clock } from 'lucide-react'

const features = [
  {
    icon: Sparkles,
    title: 'AI智能创作',
    description: '基于Agnes强大的AI能力，一键生成爆款漫剧故事、角色设定和分镜脚本，让创作更高效',
    image: '/feature-story.jpg',
  },
  {
    icon: Zap,
    title: '工作流自动化',
    description: '从故事创作到视频生成的完整工作流，四步搞定漫剧制作，流程可视化，进度一目了然',
    image: '/feature-workspace.jpg',
  },
  {
    icon: Play,
    title: '视频一键导出',
    description: '智能分镜编排，支持多种时长配置，自动生成高清视频，直接分享到各大短视频平台',
    image: '/feature-video.jpg',
  },
]

const stats = [
  { value: '50K+', label: '创作者信赖', icon: Users },
  { value: '1M+', label: '视频产出', icon: Play },
  { value: '98%', label: '好评率', icon: TrendingUp },
  { value: '<30分钟', label: '平均制作时长', icon: Clock },
]

export default function Home({ onNavigate }) {
  return (
    <div className="min-h-screen pt-16">
      <section className="relative overflow-hidden bg-gradient-to-br from-bg-page via-[#1a1035] to-bg-page">
        <div className="absolute inset-0 opacity-30">
          <div className="absolute top-1/4 left-1/4 w-96 h-96 rounded-full blur-[100px] bg-primary" />
          <div className="absolute bottom-1/4 right-1/4 w-64 h-64 rounded-full blur-[80px] bg-[#8b5cf6]" />
        </div>
        
        <div className="relative max-w-6xl mx-auto px-4 lg:px-8 py-20 lg:py-32">
          <div className="text-center max-w-4xl mx-auto">
            <div className="inline-flex items-center gap-2 px-4 py-2 rounded-full mb-8 bg-primary-muted border border-border-default">
              <Sparkles className="w-4 h-4 text-primary" />
              <span className="text-sm font-medium text-text-secondary">AI驱动的漫剧视频制作平台</span>
            </div>
            
            <h1 className="text-4xl lg:text-6xl font-bold tracking-tight mb-6 leading-tight text-text-primary">
              让AI帮你创作
              <br />
              <span className="text-primary">爆款漫剧</span>
            </h1>
            
            <p className="text-lg lg:text-xl mb-10 max-w-2xl mx-auto text-text-secondary">
              从故事构思到视频生成，四步完成专业漫剧制作。
              零基础也能轻松上手，打造属于你的短视频爆款。
            </p>
            
            <div className="flex flex-col sm:flex-row items-center justify-center gap-4">
              <button 
                onClick={() => onNavigate('workspace')}
                className="px-8 py-4 rounded-xl font-semibold text-base flex items-center gap-2 transition-all duration-200 hover:scale-105 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse shadow-[0_0_20px_rgba(99,102,241,0.15)]"
              >
                开始创作
                <ArrowRight className="w-5 h-5" />
              </button>
              <button 
                onClick={() => onNavigate('canvas')}
                className="px-8 py-4 rounded-xl font-semibold text-base flex items-center gap-2 transition-all duration-200 bg-bg-surface text-text-primary border border-border-default hover:border-border-hover"
              >
                <LayoutGrid className="w-5 h-5" />
                打开画布
              </button>
            </div>
          </div>
        </div>
      </section>

      <section className="py-16 bg-bg-page">
        <div className="max-w-6xl mx-auto px-4 lg:px-8">
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-6 lg:gap-8">
            {stats.map((stat) => (
              <div key={stat.label} className="text-center p-6 rounded-xl bg-bg-surface border border-border-default">
                <stat.icon className="w-8 h-8 mx-auto mb-4 text-primary" />
                <div className="text-3xl lg:text-4xl font-bold mb-2 text-text-primary">{stat.value}</div>
                <div className="text-sm text-text-secondary">{stat.label}</div>
              </div>
            ))}
          </div>
        </div>
      </section>

      <section className="py-20 bg-bg-elevated">
        <div className="max-w-6xl mx-auto px-4 lg:px-8">
          <div className="text-center mb-16">
            <h2 className="text-3xl lg:text-4xl font-bold mb-4 text-text-primary">为什么选择漫剧工厂</h2>
            <p className="text-lg max-w-2xl mx-auto text-text-secondary">
              一站式漫剧制作解决方案，让创作变得简单高效
            </p>
          </div>
          
          <div className="grid md:grid-cols-2 lg:grid-cols-3 gap-6">
            {features.map((feature) => (
              <div 
                key={feature.title}
                className="group p-6 rounded-xl transition-all duration-300 bg-bg-surface border border-border-default hover:border-border-hover hover:shadow-lg"
              >
                <div className="w-12 h-12 rounded-lg flex items-center justify-center mb-4 transition-colors duration-200 bg-primary-muted group-hover:bg-primary/20">
                  <feature.icon className="w-6 h-6 text-primary" />
                </div>
                <h3 className="text-xl font-semibold mb-3 text-text-primary">{feature.title}</h3>
                <p className="text-sm leading-relaxed text-text-secondary">{feature.description}</p>
              </div>
            ))}
          </div>
        </div>
      </section>

      <section className="py-20 bg-bg-page">
        <div className="max-w-6xl mx-auto px-4 lg:px-8">
          <div className="text-center mb-12">
            <h2 className="text-3xl lg:text-4xl font-bold mb-4 text-text-primary">工作流概览</h2>
            <p className="text-lg text-text-secondary">四步完成专业漫剧制作</p>
          </div>
          
          <div className="relative">
            <div className="hidden lg:block absolute top-1/2 left-0 right-0 h-0.5 -translate-y-1/2 bg-border-default" />
            
            <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-6 relative">
              {[
                { step: '01', title: '故事创作', desc: 'AI生成爆款剧情', color: 'bg-primary/20 text-primary' },
                { step: '02', title: '素材提取', desc: '智能解析角色场景', color: 'bg-[#8b5cf6]/20 text-[#8b5cf6]' },
                { step: '03', title: '分镜制作', desc: '可视化镜头编排', color: 'bg-[#ec4899]/20 text-[#ec4899]' },
                { step: '04', title: '视频生成', desc: '一键导出高清视频', color: 'bg-[#22c55e]/20 text-[#22c55e]' },
              ].map((item, index) => (
                <div key={item.step} className="relative">
                  <div className="p-6 rounded-xl text-center transition-all duration-300 hover:scale-105 bg-bg-surface border border-border-default">
                    <div className={`w-16 h-16 rounded-full mx-auto mb-4 flex items-center justify-center text-xl font-bold ${item.color}`}>
                      {item.step}
                    </div>
                    <h3 className="text-lg font-semibold mb-2 text-text-primary">{item.title}</h3>
                    <p className="text-sm text-text-secondary">{item.desc}</p>
                  </div>
                  {index < 3 && (
                    <div className="hidden lg:flex absolute top-1/2 -right-3 w-6 h-6 rounded-full items-center justify-center z-10 bg-bg-page border-2 border-border-default">
                      <ArrowRight className="w-4 h-4 text-primary" />
                    </div>
                  )}
                </div>
              ))}
            </div>
          </div>
        </div>
      </section>

      <section className="py-20 bg-gradient-to-br from-primary/5 to-[#8b5cf6]/8">
        <div className="max-w-3xl mx-auto px-4 lg:px-8 text-center">
          <h2 className="text-3xl lg:text-4xl font-bold mb-6 text-text-primary">准备好开始创作了吗？</h2>
          <p className="text-lg mb-10 text-text-secondary">
            加入50,000+创作者，用AI打造属于你的爆款漫剧
          </p>
          <div className="flex flex-col sm:flex-row items-center justify-center gap-4">
            <button 
              onClick={() => onNavigate('workspace')}
              className="px-8 py-4 rounded-xl font-semibold text-base flex items-center gap-2 transition-all duration-200 hover:scale-105 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse shadow-[0_0_20px_rgba(99,102,241,0.15)]"
            >
              立即开始
              <ArrowRight className="w-5 h-5" />
            </button>
            <button 
              onClick={() => onNavigate('template-market')}
              className="px-8 py-4 rounded-xl font-semibold text-base flex items-center gap-2 transition-all duration-200 bg-transparent text-text-primary border border-border-default hover:border-border-hover"
            >
              <LayoutTemplate className="w-5 h-5" />
              浏览模板
            </button>
          </div>
        </div>
      </section>
    </div>
  )
}
