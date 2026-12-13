
import { useState, useEffect } from 'react';
import Navigation, { subNavOfPage } from './components/Navigation';
import Home from './pages/Home';
import Workspace from './pages/Workspace';
import Series from './pages/Series';
import RequirementConfirmation from './pages/RequirementConfirmation';
import StoryCreation from './pages/StoryCreation';
import AssetExtraction from './pages/AssetExtraction';
import Storyboard from './pages/Storyboard';
import Canvas from './pages/Canvas';
import CanvasList from './pages/CanvasList';
import CanvasDetail from './pages/CanvasDetail';
import Replicate from './pages/Replicate';
import VideoGeneration from './pages/VideoGeneration';
import AssetLibrary from './pages/AssetLibrary';
import TemplateMarket from './pages/TemplateMarket';
import SkillCenter from './pages/SkillCenter';

// hash 形如 #canvas / #canvas/12（画布 v2 详情页带 id 深链）
const parseHash = () => {
  const raw = (typeof window !== 'undefined' && window.location.hash.slice(1)) || 'home';
  const [page, param] = raw.split('/');
  return { page: page || 'home', param: param || null };
};

function App() {
  const [route, setRoute] = useState(parseHash);
  const [currentProject, setCurrentProject] = useState(null);
  const currentPage = route.page;
  const canvasId = route.page === 'canvas' && route.param ? Number(route.param) : null;

  // 支持详情页内部改 hash（如生成后跳转）与浏览器前进/后退
  useEffect(() => {
    const onHashChange = () => setRoute(parseHash());
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  const go = (page, param) => {
    setRoute({ page, param: param || null });
    if (typeof window !== 'undefined') window.location.hash = param ? `${page}/${param}` : page;
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  const handleNavigate = (page) => go(page);

  const handleSelectProject = (project) => {
    setCurrentProject(project);
  };

  const handleSaveProject = (updatedProject) => {
    setCurrentProject(updatedProject);
  };

  const renderPage = () => {
    switch (currentPage) {
      case 'home':
        return <Home onNavigate={handleNavigate} />;
      case 'workspace':
        return (
          <Workspace
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'series':
        return (
          <Series
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'requirement':
        return (
          <RequirementConfirmation
            onNavigate={handleNavigate}
            onSelectProject={handleSelectProject}
          />
        );
      case 'story':
        return (
          <StoryCreation 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'asset':
        return (
          <AssetExtraction 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'storyboard':
        return (
          <Storyboard 
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      // 画布 v2：导航「画布」= 独立列表页；#canvas/<id> = 独立详情页。
      // 旧的「项目内画布」（写 projects.canvasData 那套）保留在 #project-canvas，不受影响。
      case 'canvas':
        if (canvasId) {
          return (
            <CanvasDetail
              canvasId={canvasId}
              onNavigate={handleNavigate}
            />
          );
        }
        return (
          <CanvasList
            onNavigate={handleNavigate}
            onOpenCanvas={(id) => go('canvas', id)}
          />
        );
      case 'project-canvas':
        return (
          <Canvas
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'replicate':
        return <Replicate currentProject={currentProject} onNavigate={handleNavigate} />;
      case 'video':
        return (
          <VideoGeneration
            currentProject={currentProject}
            onNavigate={handleNavigate}
          />
        );
      case 'asset-library':
        return (
          <AssetLibrary
            currentProject={currentProject}
            onNavigate={handleNavigate}
            onSave={handleSaveProject}
          />
        );
      case 'template-market':
        return <TemplateMarket onNavigate={handleNavigate} />;
      case 'skills':
        return <SkillCenter skillId={route.param} />;
      default:
        return <Home onNavigate={handleNavigate} />;
    }
  };

  return (
    <div className="min-h-screen bg-bg-page">
      <Navigation currentPage={currentPage} onNavigate={handleNavigate} />
      {/* 项目线渲染第二行步骤条（h-9），页面自带的 pt-16 之外再补 36px */}
      <main className={subNavOfPage(currentPage) ? 'min-h-screen pt-9' : 'min-h-screen'}>
        {renderPage()}
      </main>
    </div>
  );
}

export default App;
